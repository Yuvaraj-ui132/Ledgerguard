package com.ledgerguard.approval;

import java.time.Instant;
import java.util.UUID;

/**
 * Public read projection of a maker-checker adjustment approval record.
 */
public record AdjustmentApprovalView(
        UUID id,
        UUID proposalId,
        UUID breakId,
        String makerUserId,
        String makerComment,
        String checkerUserId,
        String checkerComment,
        ApprovalStatus status,
        UUID postedJournalEntryId,
        Instant createdAt,
        Instant decidedAt
) {
}
