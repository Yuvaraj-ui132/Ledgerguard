package com.ledgerguard.ledger;

/**
 * Business classification of an immutable journal entry.
 */
public enum EntryType {
    PAYMENT,
    SETTLEMENT,
    FEE,
    ADJUSTMENT,
    REVERSAL
}
