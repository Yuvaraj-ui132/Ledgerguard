package com.ledgerguard.triage;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * Deterministic offline fallback model client used when external LLM auto-configuration is disabled.
 */
@Component
@ConditionalOnProperty(name = "ledgerguard.triage.ai-enabled", havingValue = "false", matchIfMissing = true)
class DeterministicTriageModelClient implements TriageModelClient {

    @Override
    public TriageProposalOutput proposeResolution(
            ReconciliationBreakView breakView,
            List<AccountView> accounts,
            JournalEntryView candidateEntry) {
        long absVariance = Math.abs(breakView.variancePaise());

        if (breakView.breakReason() == BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE && breakView.variancePaise() < 0) {
            Optional<AccountView> expenseAccount = findFirstByType(accounts, AccountType.EXPENSE);
            Optional<AccountView> clearingAccount = findFirstByType(accounts, AccountType.ASSET)
                    .or(() -> findFirstByType(accounts, AccountType.CLEARING));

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
            Optional<AccountView> clearingAccount = findFirstByType(accounts, AccountType.ASSET)
                    .or(() -> findFirstByType(accounts, AccountType.CLEARING));
            Optional<AccountView> suspenseAccount = findFirstByType(accounts, AccountType.LIABILITY);

            if (clearingAccount.isPresent() && suspenseAccount.isPresent()) {
                return new TriageProposalOutput(
                        ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT,
                        clearingAccount.get().id(),
                        suspenseAccount.get().id(),
                        absVariance,
                        new BigDecimal("0.7800"),
                        "Unmatched bank settlement " + breakView.externalReference()
                                + " routed to suspense liability pending customer/merchant attribution.",
                        buildRefs(breakView, candidateEntry)
                );
            }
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

    private Optional<AccountView> findFirstByType(List<AccountView> accounts, AccountType type) {
        return accounts.stream().filter(a -> a.accountType() == type).findFirst();
    }

    private List<String> buildRefs(ReconciliationBreakView breakView, JournalEntryView candidateEntry) {
        if (candidateEntry != null) {
            return List.of(breakView.externalReference(), candidateEntry.referenceId());
        }
        return List.of(breakView.externalReference());
    }
}
