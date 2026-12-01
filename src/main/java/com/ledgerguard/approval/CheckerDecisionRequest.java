package com.ledgerguard.approval;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

record CheckerDecisionRequest(
        @NotBlank String checkerUserId,
        @NotNull ApprovalDecision decision,
        String checkerComment
) {
}
