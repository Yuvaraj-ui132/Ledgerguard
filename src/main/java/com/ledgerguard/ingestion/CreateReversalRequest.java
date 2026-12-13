package com.ledgerguard.ingestion;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

record CreateReversalRequest(
        @NotBlank @Size(max = 500) String reason
) {
}
