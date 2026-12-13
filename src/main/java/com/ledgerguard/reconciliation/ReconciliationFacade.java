package com.ledgerguard.reconciliation;

import org.springframework.data.domain.Page;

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

    Page<SettlementBatchResponse> listBatches(int page, int size);

    List<ReconciliationBreakView> listBreaks(BreakStatus status);

    Page<ReconciliationBreakView> listBreaks(UUID batchId, String status, int page, int size);

    ReconciliationBreakView getBreak(UUID breakId);

    Optional<ReconciliationBreakView> findBreakById(UUID breakId);

    boolean hasSettledOrPendingDuplicate(UUID currentBreakId, String sourceProvider, String externalReference);

    void transitionBreakStatus(UUID breakId, BreakStatus expectedCurrentStatus, BreakStatus newStatus);

    ReconciliationBreakView dismissDuplicateBreak(UUID breakId);

    int reopenSettlementForReversedJournal(UUID reversedJournalId, String referenceId, String reversalReason);

    boolean reopenBreakFromReversedAdjustment(
            UUID breakId,
            UUID reversedJournalId,
            UUID reversalJournalId,
            String reversalReason);
}
