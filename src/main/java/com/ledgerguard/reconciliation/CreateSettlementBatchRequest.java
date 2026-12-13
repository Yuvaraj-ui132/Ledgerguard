package com.ledgerguard.reconciliation;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

record CreateSettlementBatchRequest(
        @NotBlank @Size(max = 128) String batchReference,
        @NotBlank @Size(max = 64) String sourceProvider,
        @NotEmpty @Size(max = ReconciliationEngineService.MAX_JSON_BATCH_ITEMS,
                message = "JSON settlement batch cannot exceed 1000 items") @Valid List<ItemPayload> items
) {
    record ItemPayload(
            @NotBlank @Size(max = 128) String externalReference,
            @Positive long settledAmountPaise,
            @PositiveOrZero long reportedFeePaise,
            @Size(min = 3, max = 3) String currency,
            @NotNull Instant settledAt,
            @NotBlank @Size(max = 2000) String rawNarration
    ) {
        SettlementBatchItemInput toInput() {
            return new SettlementBatchItemInput(
                    externalReference,
                    settledAmountPaise,
                    reportedFeePaise,
                    currency,
                    settledAt,
                    rawNarration
            );
        }
    }
}
