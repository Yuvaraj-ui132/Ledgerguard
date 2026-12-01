package com.ledgerguard.reconciliation;

/**
 * Lifecycle status of an uploaded settlement batch.
 */
public enum BatchStatus {
    UPLOADED,
    PROCESSING,
    COMPLETED,
    FAILED
}
