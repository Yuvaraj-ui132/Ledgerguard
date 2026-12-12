package com.ledgerguard.ledger;

import java.util.List;

/**
 * Command to atomically post a balanced double-entry journal entry.
 */
public record PostJournalCommand(
        String referenceId,
        String description,
        EntryType entryType,
        String currency,
        String createdBy,
        List<PostingCommand> postings
) {
    public PostJournalCommand(
            String referenceId,
            String description,
            EntryType entryType,
            String createdBy,
            List<PostingCommand> postings) {
        this(referenceId, description, entryType, null, createdBy, postings);
    }
}
