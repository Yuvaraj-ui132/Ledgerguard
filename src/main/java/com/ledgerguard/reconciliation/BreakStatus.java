package com.ledgerguard.reconciliation;

/**
 * Workflow status of a reconciliation break through triage and maker-checker resolution.
 */
public enum BreakStatus {
    OPEN,
    AI_TRIAGED,
    PENDING_APPROVAL,
    RESOLVED,
    DISMISSED
}
