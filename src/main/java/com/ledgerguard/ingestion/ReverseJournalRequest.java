package com.ledgerguard.ingestion;

import jakarta.validation.constraints.NotBlank;

record ReverseJournalRequest(
        @NotBlank String reason
) {
}
