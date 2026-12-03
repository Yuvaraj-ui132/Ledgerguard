package com.ledgerguard.reconciliation;

import java.time.Instant;
import java.util.UUID;

/**
 * Public read projection of a reconciliation break exposed to triage and approval modules.
 */
public record ReconciliationBreakView(
        UUID id,
        UUID batchId,
        UUID settlementItemId,
        String sourceProvider,
        String externalReference,
        long settledAmountPaise,
        long reportedFeePaise,
        String currency,
        Instant settledAt,
        String rawNarration,
        UUID candidateJournalEntryId,
        BreakReason breakReason,
        long variancePaise,
        BreakStatus status,
        Instant createdAt,
        Instant resolvedAt
) {
}
