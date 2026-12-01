package com.ledgerguard.triage;

import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.reconciliation.ReconciliationBreakView;

import java.util.List;

/**
 * Abstraction over LLM or deterministic rule-based break triage providers.
 */
public interface TriageModelClient {

    TriageProposalOutput proposeResolution(
            ReconciliationBreakView breakView,
            List<AccountView> accounts,
            JournalEntryView candidateEntry
    );

    default String modelId() {
        return "deterministic-rules-v1";
    }

    default String promptVersion() {
        return "v1.0";
    }
}
