package com.ledgerguard.approval;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/approvals")
@RequiredArgsConstructor
class ApprovalController {

    private final ApprovalFacade approvalFacade;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    AdjustmentApprovalView submitForApproval(
            @Valid @RequestBody SubmitApprovalRequest request,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        String makerUserId = (request.makerUserId() != null && !request.makerUserId().isBlank())
                ? request.makerUserId()
                : headerUserId;
        if (makerUserId == null || makerUserId.isBlank()) {
            throw new IllegalArgumentException("makerUserId or X-User-Id header must be provided");
        }
        return approvalFacade.submitForApproval(request.proposalId(), makerUserId, request.makerComment());
    }

    @PostMapping("/{approvalId}/decision")
    AdjustmentApprovalView decide(
            @PathVariable UUID approvalId,
            @Valid @RequestBody CheckerDecisionRequest request) {
        return approvalFacade.decide(
                approvalId,
                request.checkerUserId(),
                request.decision(),
                request.checkerComment()
        );
    }

    @GetMapping
    List<AdjustmentApprovalView> listApprovals(
            @RequestParam(value = "status", required = false) ApprovalStatus status) {
        return approvalFacade.listApprovals(status);
    }
}
