package com.ledgerguard.reconciliation;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Summary view of a settlement batch with item-level outcomes and generated breaks.
 */
public record ReconciliationBatchSummary(
        UUID id,
        String batchReference,
        String sourceProvider,
        String fileSha256,
        BatchStatus status,
        int totalRows,
        int matchedExactCount,
        int matchedFeeAdjustedCount,
        int matchedFuzzyCount,
        int breakCount,
        String uploadedBy,
        Instant createdAt,
        Instant completedAt,
        List<SettlementItemView> items,
        List<ReconciliationBreakView> breaks
) {
}
