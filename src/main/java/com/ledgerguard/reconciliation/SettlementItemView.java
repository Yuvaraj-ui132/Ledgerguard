package com.ledgerguard.reconciliation;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Public read projection of a reconciled settlement item.
 */
public record SettlementItemView(
        UUID id,
        int rowNumber,
        String externalReference,
        long settledAmountPaise,
        long reportedFeePaise,
        String currency,
        Instant settledAt,
        String rawNarration,
        MatchStatus matchStatus,
        UUID matchedJournalEntryId,
        BigDecimal matchConfidence,
        String matchNotes
) {
}
