package com.ledgerguard.approval;

/**
 * Lifecycle status of a maker-checker adjustment approval request.
 */
public enum ApprovalStatus {
    PENDING_CHECKER,
    APPROVED_AND_POSTED,
    REJECTED,
    SUPERSEDED
}
