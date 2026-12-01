package com.ledgerguard.ledger;

import java.util.UUID;

/**
 * Immutable posting summary returned as part of {@link PostedJournalResult}.
 */
public record PostingSummary(
        UUID postingId,
        UUID accountId,
        PostingDirection direction,
        long amountPaise
) {
}
