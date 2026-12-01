package com.ledgerguard.ledger;

import java.util.List;

/**
 * Command to atomically post a balanced double-entry journal entry.
 */
public record PostJournalCommand(
        String referenceId,
        String description,
        EntryType entryType,
        String createdBy,
        List<PostingCommand> postings
) {
}
