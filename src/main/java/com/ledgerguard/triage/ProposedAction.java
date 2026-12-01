package com.ledgerguard.triage;

/**
 * Resolution actions an AI triage proposal can recommend for a reconciliation break.
 */
public enum ProposedAction {
    POST_FEE_ADJUSTMENT(true),
    POST_UNMATCHED_SETTLEMENT_CREDIT(true),
    WRITE_OFF_VARIANCE(true),
    ESCALATE_MANUAL_INVESTIGATION(false);

    private final boolean requiresJournalPosting;

    ProposedAction(boolean requiresJournalPosting) {
        this.requiresJournalPosting = requiresJournalPosting;
    }

    public boolean requiresJournalPosting() {
        return requiresJournalPosting;
    }
}
