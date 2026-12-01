package com.ledgerguard.ingestion;

import com.ledgerguard.ledger.AccountType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

record CreateAccountRequest(
        @NotBlank @Size(max = 64) String code,
        @NotBlank @Size(max = 255) String name,
        @NotNull AccountType accountType,
        @Size(min = 3, max = 3) String currency,
        Boolean allowOverdraft
) {
}
