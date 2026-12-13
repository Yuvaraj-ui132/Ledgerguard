package com.ledgerguard.ledger;

import java.time.Instant;
import java.util.UUID;

/**
 * Domain event emitted within the active transaction when a journal entry is reversed.
 */
public record JournalReversedEvent(
        UUID reversedJournalId,
        UUID reversalJournalId,
        String originalReferenceId,
        EntryType originalEntryType,
        String reversalReason,
        Instant reversedAt
) {
}
