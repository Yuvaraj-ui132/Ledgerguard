package com.ledgerguard.ingestion;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

record ReverseJournalRequest(
        @NotBlank String reason,
        @Size(max = 100) String approvedBy,
        @Size(max = 100) String requestedBy
) {
    ReverseJournalRequest(String reason) {
        this(reason, null, null);
    }
}
