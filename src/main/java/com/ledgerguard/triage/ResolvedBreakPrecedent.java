package com.ledgerguard.triage;

import java.util.UUID;

/**
 * Historical approved break-resolution precedent retrieved via pgvector cosine similarity.
 */
public record ResolvedBreakPrecedent(
        UUID id,
        UUID breakId,
        String provider,
        String breakReason,
        String normalizedPattern,
        String approvedAction,
        UUID debitAccountId,
        UUID creditAccountId,
        String rationale,
        double similarity) {
}
