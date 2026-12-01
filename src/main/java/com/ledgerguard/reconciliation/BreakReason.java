package com.ledgerguard.reconciliation;

/**
 * Deterministic root-cause classification for unmatched settlement items.
 */
public enum BreakReason {
    MISSING_INTERNAL_ENTRY,
    AMOUNT_MISMATCH_BEYOND_TOLERANCE,
    DUPLICATE_SETTLEMENT,
    TIMESTAMP_OUT_OF_WINDOW
}
