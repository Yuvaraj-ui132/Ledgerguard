package com.ledgerguard.ingestion;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.UUID;

record CapturePaymentRequest(
        @NotBlank @Size(max = 128) String referenceId,
        @NotNull UUID sourceAccountId,
        @NotNull UUID clearingAccountId,
        @NotNull @Positive Long amountPaise,
        @NotBlank @Size(max = 2000) String description
) {
}
