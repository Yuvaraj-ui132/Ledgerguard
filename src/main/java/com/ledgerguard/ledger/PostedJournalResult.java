package com.ledgerguard.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Public result returned after committing a balanced journal entry.
 */
public record PostedJournalResult(
        UUID journalEntryId,
        String referenceId,
        EntryType entryType,
        Instant createdAt,
        List<PostingSummary> postings
) {
}
