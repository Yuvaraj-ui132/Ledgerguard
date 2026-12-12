package com.ledgerguard.ledger;

import java.util.UUID;

/**
 * Single debit or credit leg within a {@link PostJournalCommand}.
 */
public record PostingCommand(
        UUID accountId,
        PostingDirection direction,
        long amountPaise,
        String currency
) {
    public PostingCommand(
            UUID accountId,
            PostingDirection direction,
            long amountPaise) {
        this(accountId, direction, amountPaise, null);
    }
}
