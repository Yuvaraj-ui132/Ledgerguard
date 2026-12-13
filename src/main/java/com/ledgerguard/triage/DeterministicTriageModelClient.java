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
import java.util.Set;

/**
 * Deterministic offline fallback model client used when external LLM auto-configuration is disabled.
 */
@Component
@ConditionalOnProperty(name = "ledgerguard.triage.ai-enabled", havingValue = "false", matchIfMissing = true)
class DeterministicTriageModelClient implements TriageModelClient {

    static final String DEFAULT_SUSPENSE_ACCOUNT_CODE = "SUSPENSE-CLEARING";
    static final String DEFAULT_CLEARING_ACCOUNT_CODE = "DEMO_SETTLEMENT_CLEARING";
    static final String DEFAULT_FEE_ACCOUNT_CODE = "DEMO_GATEWAY_FEE_EXPENSE";

    private final String suspenseAccountCode;
    private final String clearingAccountCode;
    private final String feeAccountCode;

    DeterministicTriageModelClient() {
        this(DEFAULT_SUSPENSE_ACCOUNT_CODE, DEFAULT_CLEARING_ACCOUNT_CODE, DEFAULT_FEE_ACCOUNT_CODE);
    }

    DeterministicTriageModelClient(String suspenseAccountCode) {
        this(suspenseAccountCode, DEFAULT_CLEARING_ACCOUNT_CODE, DEFAULT_FEE_ACCOUNT_CODE);
    }

    @Autowired
    DeterministicTriageModelClient(
            @Value("${ledgerguard.triage.suspense-account-code:" + DEFAULT_SUSPENSE_ACCOUNT_CODE + "}")
            String suspenseAccountCode,
            @Value("${ledgerguard.triage.clearing-account-code:" + DEFAULT_CLEARING_ACCOUNT_CODE + "}")
            String clearingAccountCode,
            @Value("${ledgerguard.triage.fee-account-code:" + DEFAULT_FEE_ACCOUNT_CODE + "}")
            String feeAccountCode) {
        this.suspenseAccountCode = normalizeConfiguredCode(suspenseAccountCode);
        this.clearingAccountCode = normalizeConfiguredCode(clearingAccountCode);
        this.feeAccountCode = normalizeConfiguredCode(feeAccountCode);
    }

    @Override
    public TriageProposalOutput proposeResolution(
            ReconciliationBreakView breakView,
            List<AccountView> accounts,
            JournalEntryView candidateEntry) {
        long absVariance = Math.abs(breakView.variancePaise());
        String breakCurrency = normalizeCurrency(breakView.currency());

        if (breakView.breakReason() == BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE && breakView.variancePaise() < 0) {
            Optional<AccountView> expenseAccount = findConfiguredAccount(
                    accounts, feeAccountCode, breakCurrency, Set.of(AccountType.EXPENSE));
            Optional<AccountView> clearingAccount = findConfiguredAccount(
                    accounts, clearingAccountCode, breakCurrency, Set.of(AccountType.ASSET, AccountType.CLEARING));

            if (expenseAccount.isPresent() && clearingAccount.isPresent()) {
                return new TriageProposalOutput(
                        ProposedAction.POST_FEE_ADJUSTMENT,
                        expenseAccount.get().id(),
                        clearingAccount.get().id(),
                        absVariance,
                        new BigDecimal("0.8800"),
                        "Short-settlement variance of " + absVariance + " paise on " + breakView.externalReference()
                                + " proposed as fee/deduction adjustment ("
                                + expenseAccount.get().code() + " -> " + clearingAccount.get().code() + ").",
                        buildRefs(breakView, candidateEntry)
                );
            }
            return escalateMissingAccounts(
                    breakView,
                    candidateEntry,
                    breakCurrency,
                    expenseAccount.isEmpty() ? displayCode(feeAccountCode) : null,
                    clearingAccount.isEmpty() ? displayCode(clearingAccountCode) : null
            );
        }

        if (breakView.breakReason() == BreakReason.MISSING_INTERNAL_ENTRY) {
            Optional<AccountView> clearingAccount = findConfiguredAccount(
                    accounts, clearingAccountCode, breakCurrency, Set.of(AccountType.ASSET, AccountType.CLEARING));
            Optional<AccountView> suspenseAccount = findConfiguredAccount(
                    accounts, suspenseAccountCode, breakCurrency, Set.of(AccountType.LIABILITY));

            if (clearingAccount.isPresent() && suspenseAccount.isPresent()) {
                return new TriageProposalOutput(
                        ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT,
                        clearingAccount.get().id(),
                        suspenseAccount.get().id(),
                        absVariance,
                        new BigDecimal("0.7800"),
                        "Unmatched bank settlement " + breakView.externalReference()
                                + " routed from " + clearingAccount.get().code()
                                + " to configured suspense account " + suspenseAccount.get().code()
                                + " pending customer/merchant attribution.",
                        buildRefs(breakView, candidateEntry)
                );
            }
            return escalateMissingAccounts(
                    breakView,
                    candidateEntry,
                    breakCurrency,
                    clearingAccount.isEmpty() ? displayCode(clearingAccountCode) : null,
                    suspenseAccount.isEmpty() ? displayCode(suspenseAccountCode) : null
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

    private TriageProposalOutput escalateMissingAccounts(
            ReconciliationBreakView breakView,
            JournalEntryView candidateEntry,
            String breakCurrency,
            String firstMissingCode,
            String secondMissingCode) {
        String missingSummary;
        if (firstMissingCode != null && secondMissingCode != null) {
            missingSummary = firstMissingCode + ", " + secondMissingCode;
        } else if (firstMissingCode != null) {
            missingSummary = firstMissingCode;
        } else {
            missingSummary = secondMissingCode;
        }
        return new TriageProposalOutput(
                ProposedAction.ESCALATE_MANUAL_INVESTIGATION,
                null,
                null,
                0L,
                new BigDecimal("0.6000"),
                "Configured triage account(s) unavailable in currency " + breakCurrency
                        + " (" + missingSummary + ") for " + breakView.externalReference()
                        + "; manual review required.",
                buildRefs(breakView, candidateEntry)
        );
    }

    private Optional<AccountView> findConfiguredAccount(
            List<AccountView> accounts,
            String configuredCode,
            String breakCurrency,
            Set<AccountType> allowedTypes) {
        if (configuredCode.isBlank()) {
            return Optional.empty();
        }
        String targetCode = configuredCode.trim().toUpperCase(Locale.ROOT);
        return accounts.stream()
                .filter(a -> allowedTypes.contains(a.accountType()))
                .filter(a -> a.code() != null && a.code().trim().toUpperCase(Locale.ROOT).equals(targetCode))
                .filter(a -> normalizeCurrency(a.currency()).equals(breakCurrency))
                .findFirst();
    }

    private static String normalizeConfiguredCode(String code) {
        return (code != null && !code.isBlank()) ? code.trim() : "";
    }

    private static String displayCode(String code) {
        return (code == null || code.isBlank()) ? "<unset>" : code;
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
