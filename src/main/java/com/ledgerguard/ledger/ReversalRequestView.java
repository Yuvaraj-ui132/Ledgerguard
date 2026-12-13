package com.ledgerguard.ledger;

import java.time.Instant;
import java.util.UUID;

/**
 * Public view of a two-step journal reversal request and its approval status.
 */
public record ReversalRequestView(
        UUID id,
        UUID journalEntryId,
        String journalReferenceId,
        EntryType journalEntryType,
        String currency,
        String reason,
        ReversalRequestStatus status,
        String requestedBy,
        Instant requestedAt,
        String approvedBy,
        Instant approvedAt,
        UUID reversalJournalId
) {
}
