package com.ledgerguard.ingestion;

import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.PostingDirection;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

record CreateJournalRequest(
        @NotBlank @Size(max = 128) String referenceId,
        @NotBlank @Size(max = 2000) String description,
        @NotNull EntryType entryType,
        @Size(min = 3, max = 3) String currency,
        @NotEmpty @Size(max = 100) @Valid List<PostingRequest> postings
) {
    CreateJournalRequest(
            String referenceId,
            String description,
            EntryType entryType,
            List<PostingRequest> postings) {
        this(referenceId, description, entryType, null, postings);
    }

    record PostingRequest(
            @NotNull UUID accountId,
            @NotNull PostingDirection direction,
            @NotNull @Positive Long amountPaise,
            @Size(min = 3, max = 3) String currency
    ) {
        PostingRequest(
                UUID accountId,
                PostingDirection direction,
                Long amountPaise) {
            this(accountId, direction, amountPaise, null);
        }
    }
}
