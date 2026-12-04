package com.ledgerguard.approval;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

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
        String authenticatedUser = requireAuthenticatedPrincipal();
        if (request.makerUserId() != null && !request.makerUserId().isBlank()
                && !request.makerUserId().trim().equalsIgnoreCase(authenticatedUser)) {
            throw new AccessDeniedException("makerUserId does not match authenticated JWT subject");
        }
        if (headerUserId != null && !headerUserId.isBlank()
                && !headerUserId.trim().equalsIgnoreCase(authenticatedUser)) {
            throw new AccessDeniedException("X-User-Id header does not match authenticated JWT subject");
        }
        return approvalFacade.submitForApproval(request.proposalId(), authenticatedUser, request.makerComment());
    }

    @PostMapping("/{approvalId}/decision")
    AdjustmentApprovalView decide(
            @PathVariable UUID approvalId,
            @Valid @RequestBody CheckerDecisionRequest request) {
        String authenticatedUser = requireAuthenticatedPrincipal();
        if (request.checkerUserId() != null && !request.checkerUserId().isBlank()
                && !request.checkerUserId().trim().equalsIgnoreCase(authenticatedUser)) {
            throw new AccessDeniedException("checkerUserId does not match authenticated JWT subject");
        }
        return approvalFacade.decide(
                approvalId,
                authenticatedUser,
                request.decision(),
                request.checkerComment()
        );
    }

    @GetMapping
    ResponseEntity<Page<AdjustmentApprovalView>> listApprovals(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(approvalFacade.listApprovals(status, page, size));
    }

    private String requireAuthenticatedPrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            throw new AccessDeniedException("Authenticated JWT principal is required");
        }
        return auth.getName();
    }
}
