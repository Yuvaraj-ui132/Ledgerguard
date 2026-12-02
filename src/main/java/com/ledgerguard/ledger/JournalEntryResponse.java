package com.ledgerguard.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Public response representation of a posted or reversal journal entry.
 */
public record JournalEntryResponse(
        UUID journalEntryId,
        String referenceId,
        String description,
        EntryType entryType,
        UUID reversedJournalId,
        String reversalReason,
        Instant createdAt,
        List<PostingSummary> postings
) {
}
