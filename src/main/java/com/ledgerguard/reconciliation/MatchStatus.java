package com.ledgerguard.reconciliation;

/**
 * Outcome of the 3-pass matching engine for a single settlement item.
 */
public enum MatchStatus {
    UNMATCHED,
    MATCHED_EXACT,
    MATCHED_FEE_ADJUSTED,
    MATCHED_FUZZY_WINDOW,
    BREAK
}
