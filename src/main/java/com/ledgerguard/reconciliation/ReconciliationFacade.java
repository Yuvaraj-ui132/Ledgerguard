package com.ledgerguard.reconciliation;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Public module API for uploading settlement batches, querying results, and managing break states.
 */
public interface ReconciliationFacade {

    ReconciliationBatchSummary processCsvBatch(
            String batchReference,
            String sourceProvider,
            byte[] csvContent,
            String uploadedBy
    );

    ReconciliationBatchSummary processJsonBatch(
            String batchReference,
            String sourceProvider,
            String payloadSha256,
            List<SettlementBatchItemInput> items,
            String uploadedBy
    );

    ReconciliationBatchSummary getBatch(UUID batchId);

    List<ReconciliationBreakView> listBreaks(BreakStatus status);

    ReconciliationBreakView getBreak(UUID breakId);

    Optional<ReconciliationBreakView> findBreakById(UUID breakId);

    void transitionBreakStatus(UUID breakId, BreakStatus expectedCurrentStatus, BreakStatus newStatus);
}
