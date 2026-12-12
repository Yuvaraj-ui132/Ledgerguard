package com.ledgerguard.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Public read projection of a posted journal entry for downstream reconciliation.
 */
public record JournalEntryView(
        UUID id,
        String referenceId,
        String description,
        EntryType entryType,
        long totalAmountPaise,
        Instant createdAt,
        List<PostingSummary> postings,
        String currency
) {
    public JournalEntryView(
            UUID id,
            String referenceId,
            String description,
            EntryType entryType,
            long totalAmountPaise,
            Instant createdAt,
            List<PostingSummary> postings) {
        this(id, referenceId, description, entryType, totalAmountPaise, createdAt, postings, "INR");
    }
}
