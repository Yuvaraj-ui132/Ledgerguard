package com.ledgerguard.approval;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

record SubmitApprovalRequest(
        @NotNull UUID proposalId,
        String makerUserId,
        String makerComment
) {
}
