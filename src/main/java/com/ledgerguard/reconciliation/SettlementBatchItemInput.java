package com.ledgerguard.reconciliation;

import java.time.Instant;

/**
 * Input line item for JSON-based settlement batch ingestion.
 */
public record SettlementBatchItemInput(
        String externalReference,
        long settledAmountPaise,
        long reportedFeePaise,
        String currency,
        Instant settledAt,
        String rawNarration
) {
}
