package com.ledgerguard.reconciliation;

import java.time.Instant;
import java.util.UUID;

/**
 * Lightweight projection of a settlement batch for paginated batch listing endpoints.
 */
public record SettlementBatchResponse(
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
        Instant completedAt
) {

    static SettlementBatchResponse from(SettlementBatchEntity batch) {
        return new SettlementBatchResponse(
                batch.getId(),
                batch.getBatchReference(),
                batch.getSourceProvider(),
                batch.getFileSha256().trim(),
                batch.getStatus(),
                batch.getTotalRows(),
                batch.getMatchedExactCount(),
                batch.getMatchedFeeAdjustedCount(),
                batch.getMatchedFuzzyCount(),
                batch.getBreakCount(),
                batch.getUploadedBy(),
                batch.getCreatedAt(),
                batch.getCompletedAt()
        );
    }
}
