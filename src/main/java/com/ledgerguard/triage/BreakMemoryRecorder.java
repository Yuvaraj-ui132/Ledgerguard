package com.ledgerguard.triage;

import java.util.UUID;

/**
 * Public contract allowing the approval module to persist Checker-approved break resolutions
 * into the pgvector precedent store for future RAG triage retrieval.
 */
public interface BreakMemoryRecorder {

    void recordApprovedBreakResolution(
            UUID breakId,
            String provider,
            String breakReason,
            String rawNarration,
            ProposedAction approvedAction,
            UUID debitAccountId,
            UUID creditAccountId,
            String rationale);

    void invalidatePrecedentForBreak(UUID breakId);
}
