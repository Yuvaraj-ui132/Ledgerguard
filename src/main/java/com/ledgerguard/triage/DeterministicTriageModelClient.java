package com.ledgerguard.triage;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Deterministic offline fallback model client used when external LLM auto-configuration is disabled.
 */
@Component
@ConditionalOnProperty(name = "ledgerguard.triage.ai-enabled", havingValue = "false", matchIfMissing = true)
class DeterministicTriageModelClient implements TriageModelClient {

    static final String DEFAULT_SUSPENSE_ACCOUNT_CODE = "SUSPENSE-CLEARING";

    private final String suspenseAccountCode;

    DeterministicTriageModelClient() {
        this(DEFAULT_SUSPENSE_ACCOUNT_CODE);
    }

    @Autowired
    DeterministicTriageModelClient(
            @Value("${ledgerguard.triage.suspense-account-code:" + DEFAULT_SUSPENSE_ACCOUNT_CODE + "}")
            String suspenseAccountCode) {
        this.suspenseAccountCode = (suspenseAccountCode != null && !suspenseAccountCode.isBlank())
                ? suspenseAccountCode.trim()
                : "";
    }

    @Override
    public TriageProposalOutput proposeResolution(
            ReconciliationBreakView breakView,
            List<AccountView> accounts,
            JournalEntryView candidateEntry) {
        long absVariance = Math.abs(breakView.variancePaise());
        String breakCurrency = normalizeCurrency(breakView.currency());

        if (breakView.breakReason() == BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE && breakView.variancePaise() < 0) {
            Optional<AccountView> expenseAccount = findFirstByTypeAndCurrency(accounts, AccountType.EXPENSE, breakCurrency);
            Optional<AccountView> clearingAccount = findFirstByTypeAndCurrency(accounts, AccountType.ASSET, breakCurrency)
                    .or(() -> findFirstByTypeAndCurrency(accounts, AccountType.CLEARING, breakCurrency));

            if (expenseAccount.isPresent() && clearingAccount.isPresent()) {
                return new TriageProposalOutput(
                        ProposedAction.POST_FEE_ADJUSTMENT,
                        expenseAccount.get().id(),
                        clearingAccount.get().id(),
                        absVariance,
                        new BigDecimal("0.8800"),
                        "Short-settlement variance of " + absVariance + " paise on " + breakView.externalReference()
                                + " proposed as fee/deduction adjustment.",
                        buildRefs(breakView, candidateEntry)
                );
            }
        }

        if (breakView.breakReason() == BreakReason.MISSING_INTERNAL_ENTRY) {
            Optional<AccountView> clearingAccount = findFirstByTypeAndCurrency(accounts, AccountType.ASSET, breakCurrency)
                    .or(() -> findFirstByTypeAndCurrency(accounts, AccountType.CLEARING, breakCurrency));
            Optional<AccountView> suspenseAccount = findConfiguredSuspenseAccount(accounts, breakCurrency);

            if (clearingAccount.isPresent() && suspenseAccount.isPresent()) {
                return new TriageProposalOutput(
                        ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT,
                        clearingAccount.get().id(),
                        suspenseAccount.get().id(),
                        absVariance,
                        new BigDecimal("0.7800"),
                        "Unmatched bank settlement " + breakView.externalReference()
                                + " routed to configured suspense account " + suspenseAccount.get().code()
                                + " pending customer/merchant attribution.",
                        buildRefs(breakView, candidateEntry)
                );
            }
            return new TriageProposalOutput(
                    ProposedAction.ESCALATE_MANUAL_INVESTIGATION,
                    null,
                    null,
                    0L,
                    new BigDecimal("0.6000"),
                    "No configured suspense account ("
                            + (suspenseAccountCode.isBlank() ? "<unset>" : suspenseAccountCode)
                            + ") available in currency " + breakCurrency
                            + " for " + breakView.externalReference() + "; manual review required.",
                    buildRefs(breakView, candidateEntry)
            );
        }

        return new TriageProposalOutput(
                ProposedAction.ESCALATE_MANUAL_INVESTIGATION,
                null,
                null,
                0L,
                new BigDecimal("0.6000"),
                "Insufficient deterministic evidence to propose an automated ledger adjustment for "
                        + breakView.externalReference(),
                buildRefs(breakView, candidateEntry)
        );
    }

    private Optional<AccountView> findFirstByTypeAndCurrency(
            List<AccountView> accounts,
            AccountType type,
            String breakCurrency) {
        return accounts.stream()
                .filter(a -> a.accountType() == type)
                .filter(a -> normalizeCurrency(a.currency()).equals(breakCurrency))
                .findFirst();
    }

    private Optional<AccountView> findConfiguredSuspenseAccount(List<AccountView> accounts, String breakCurrency) {
        if (suspenseAccountCode.isBlank()) {
            return Optional.empty();
        }
        String targetCode = suspenseAccountCode.trim().toUpperCase(Locale.ROOT);
        return accounts.stream()
                .filter(a -> a.accountType() == AccountType.LIABILITY)
                .filter(a -> a.code() != null && a.code().trim().toUpperCase(Locale.ROOT).equals(targetCode))
                .filter(a -> normalizeCurrency(a.currency()).equals(breakCurrency))
                .findFirst();
    }

    private static String normalizeCurrency(String rawCurrency) {
        return (rawCurrency == null || rawCurrency.isBlank())
                ? "INR"
                : rawCurrency.trim().toUpperCase(Locale.ROOT);
    }

    private List<String> buildRefs(ReconciliationBreakView breakView, JournalEntryView candidateEntry) {
        if (candidateEntry != null) {
            return List.of(breakView.externalReference(), candidateEntry.referenceId());
        }
        return List.of(breakView.externalReference());
    }
}
