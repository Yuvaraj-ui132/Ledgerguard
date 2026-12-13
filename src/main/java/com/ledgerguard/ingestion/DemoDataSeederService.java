package com.ledgerguard.ingestion;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.shared.AuditHelper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Idempotent local-development seeder creating demo accounts, sample payment captures,
 * and a ready-to-upload Razorpay reconciliation CSV with exact, fee-deducted, and unmatched items.
 */
@Service
@Profile({"local", "dev", "test"})
@RequiredArgsConstructor
public class DemoDataSeederService {

    static final String CODE_SETTLEMENT_CLEARING = "DEMO_SETTLEMENT_CLEARING";
    static final String CODE_GATEWAY_FEE_EXPENSE = "DEMO_GATEWAY_FEE_EXPENSE";
    static final String CODE_GST_INPUT_CREDIT = "DEMO_GST_INPUT_CREDIT";
    static final String CODE_MERCHANT_PAYABLE = "DEMO_MERCHANT_PAYABLE";
    static final String CODE_SUSPENSE_CLEARING = "SUSPENSE-CLEARING";

    private static final String SYSTEM_ACTOR = "demo.seeder";
    private static final List<DemoAccountSpec> DEMO_ACCOUNTS = List.of(
            new DemoAccountSpec(CODE_SETTLEMENT_CLEARING, "Demo Settlement Clearing Asset", AccountType.ASSET),
            new DemoAccountSpec(CODE_GATEWAY_FEE_EXPENSE, "Demo Gateway Fee Expense", AccountType.EXPENSE),
            new DemoAccountSpec(CODE_GST_INPUT_CREDIT, "Demo GST Input Credit Asset", AccountType.ASSET),
            new DemoAccountSpec(CODE_MERCHANT_PAYABLE, "Demo Merchant Payable Liability", AccountType.LIABILITY),
            new DemoAccountSpec(CODE_SUSPENSE_CLEARING, "Unmatched Settlement Suspense Clearing", AccountType.LIABILITY)
    );
    private static final List<DemoPaymentSpec> DEMO_PAYMENTS = List.of(
            new DemoPaymentSpec("demo-seed-rzp-901", "RZP_TXN_901", 10_000L, "Demo Razorpay payment capture RZP_TXN_901"),
            new DemoPaymentSpec("demo-seed-rzp-902", "RZP_TXN_902", 25_000L, "Demo Razorpay payment capture RZP_TXN_902"),
            new DemoPaymentSpec("demo-seed-rzp-903", "RZP_TXN_903", 50_000L, "Demo Razorpay payment capture RZP_TXN_903")
    );

    private final LedgerFacade ledgerFacade;
    private final IdempotentIngestionService idempotentIngestionService;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final AuditHelper auditHelper;

    @Transactional
    public DemoSeedResponse seedDemoData() {
        SecurityContext previousContext = SecurityContextHolder.getContext();
        SecurityContext systemContext = SecurityContextHolder.createEmptyContext();
        systemContext.setAuthentication(new UsernamePasswordAuthenticationToken(
                SYSTEM_ACTOR,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_INGESTION"), new SimpleGrantedAuthority("ROLE_ADMIN"))
        ));
        SecurityContextHolder.setContext(systemContext);

        try {
            Map<String, UUID> existingByCode = ledgerFacade.listAccounts().stream()
                    .collect(Collectors.toMap(AccountView::code, AccountView::id, (first, second) -> first, LinkedHashMap::new));

            boolean allAccountsPresent = DEMO_ACCOUNTS.stream()
                    .allMatch(spec -> existingByCode.containsKey(spec.code()));
            boolean allKeysPresent = DEMO_PAYMENTS.stream()
                    .allMatch(spec -> idempotencyKeyRepository.existsById(spec.idempotencyKey()));
            boolean alreadySeeded = allAccountsPresent && allKeysPresent;

            Map<String, UUID> demoAccounts = new LinkedHashMap<>();
            for (DemoAccountSpec spec : DEMO_ACCOUNTS) {
                UUID accountId = existingByCode.get(spec.code());
                if (accountId == null) {
                    accountId = ledgerFacade.createAccount(spec.code(), spec.name(), spec.accountType(), "INR").id();
                }
                demoAccounts.put(spec.code(), accountId);
            }

            UUID clearingAccountId = demoAccounts.get(CODE_SETTLEMENT_CLEARING);
            UUID merchantPayableId = demoAccounts.get(CODE_MERCHANT_PAYABLE);

            for (DemoPaymentSpec payment : DEMO_PAYMENTS) {
                CapturePaymentRequest request = new CapturePaymentRequest(
                        payment.referenceId(),
                        merchantPayableId,
                        clearingAccountId,
                        payment.amountPaise(),
                        payment.description()
                );
                idempotentIngestionService.executeIdempotent(
                        payment.idempotencyKey(),
                        request,
                        () -> ledgerFacade.findEntryByReferenceId(payment.referenceId())
                                .map(existing -> new PostedJournalResult(
                                        existing.id(),
                                        existing.referenceId(),
                                        existing.entryType(),
                                        existing.createdAt(),
                                        existing.postings()
                                ))
                                .orElseGet(() -> ledgerFacade.postJournalEntry(new PostJournalCommand(
                                        payment.referenceId(),
                                        payment.description(),
                                        EntryType.PAYMENT,
                                        SYSTEM_ACTOR,
                                        List.of(
                                                new PostingCommand(clearingAccountId, PostingDirection.DEBIT, payment.amountPaise()),
                                                new PostingCommand(merchantPayableId, PostingDirection.CREDIT, payment.amountPaise())
                                        )
                                )))
                );
            }

            List<String> seededRefs = DEMO_PAYMENTS.stream()
                    .map(DemoPaymentSpec::referenceId)
                    .toList();

            return new DemoSeedResponse(
                    alreadySeeded,
                    Map.copyOf(demoAccounts),
                    seededRefs,
                    buildSampleRazorpayCsv()
            );
        } finally {
            SecurityContextHolder.setContext(previousContext);
        }
    }

    private String buildSampleRazorpayCsv() {
        String settledAt = auditHelper.now().truncatedTo(ChronoUnit.SECONDS).toString();
        return String.join("\n",
                "external_reference,settled_amount_paise,reported_fee_paise,currency,settled_at,raw_narration",
                "RZP_TXN_901,10000,0,INR," + settledAt + ",RAZORPAY SETTLEMENT RZP_TXN_901 EXACT MATCH",
                "RZP_TXN_902,24410,590,INR," + settledAt + ",RAZORPAY MDR PLUS 18PCT GST FEE DEDUCTION RZP_TXN_902",
                "RZP_TXN_999,15000,0,INR," + settledAt + ",RAZORPAY T+1 PAYOUT SETTLEMENT RZP_TXN_999 UNMATCHED"
        );
    }

    private record DemoAccountSpec(String code, String name, AccountType accountType) {
    }

    private record DemoPaymentSpec(String idempotencyKey, String referenceId, long amountPaise, String description) {
    }
}
