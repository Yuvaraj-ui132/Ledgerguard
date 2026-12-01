package com.ledgerguard.approval;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

record CheckerDecisionRequest(
        String checkerUserId,
        @NotNull ApprovalDecision decision,
        String checkerComment
) {
}
