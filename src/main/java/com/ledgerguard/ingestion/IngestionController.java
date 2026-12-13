package com.ledgerguard.ingestion;

import tools.jackson.databind.JsonNode;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import com.ledgerguard.shared.LedgerGuardMetrics;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Validated
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
class IngestionController {

    private final LedgerFacade ledgerFacade;
    private final IdempotentIngestionService idempotentIngestionService;
    private final AuditHelper auditHelper;
    private final LedgerGuardMetrics metrics;

    @PostMapping("/accounts")
    @ResponseStatus(HttpStatus.CREATED)
    AccountView createAccount(@Valid @RequestBody CreateAccountRequest request) {
        if (!hasAnyRole("ROLE_OPS_MAKER", "ROLE_OPS_CHECKER", "ROLE_ADMIN")) {
            throw new AccessDeniedException(
                    "Only OPS_MAKER, OPS_CHECKER, or ADMIN may create ledger accounts");
        }
        return ledgerFacade.createAccount(
                request.code(),
                request.name(),
                request.accountType(),
                request.currency(),
                Boolean.TRUE.equals(request.allowOverdraft())
        );
    }

    @GetMapping("/accounts/{id}")
    AccountView getAccount(@PathVariable UUID id) {
        return ledgerFacade.getAccount(id);
    }

    @PostMapping("/journals")
    ResponseEntity<JsonNode> postJournal(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String idempotencyKey,
            @Valid @RequestBody CreateJournalRequest request) {
        validateExternalReferenceId(request.referenceId());
        if (request.entryType() != EntryType.PAYMENT) {
            if (!hasAnyRole("ROLE_ADMIN") && hasAnyRole("ROLE_INGESTION")) {
                throw new AccessDeniedException(
                        "INGESTION principals may only post PAYMENT journals via /api/v1/journals");
            }
            throw new BusinessRuleViolationException(
                    "Direct " + request.entryType()
                            + " posting via /api/v1/journals is blocked; reversals require /api/v1/journals/{id}/reverse and adjustments/fees/settlements require Four-Eyes Maker-Checker /api/v1/approvals");
        }
        validatePaymentPostings(request.postings().stream()
                .map(p -> new PostingAccountSpec(p.accountId(), p.direction()))
                .toList());
        PostJournalCommand command = new PostJournalCommand(
                request.referenceId(),
                request.description(),
                request.entryType(),
                request.currency(),
                auditHelper.currentActor(),
                request.postings().stream()
                        .map(p -> new PostingCommand(p.accountId(), p.direction(), p.amountPaise(), p.currency()))
                        .toList()
        );
        AtomicBoolean newlyExecuted = new AtomicBoolean(false);
        ResponseEntity<JsonNode> response = idempotentIngestionService.executeIdempotent(
                idempotencyKey,
                request,
                () -> {
                    newlyExecuted.set(true);
                    return ledgerFacade.postJournalEntry(command);
                }
        );
        if (metrics != null) {
            metrics.recordPaymentCaptured(!newlyExecuted.get());
        }
        return response;
    }

    @PostMapping("/payments")
    ResponseEntity<JsonNode> capturePayment(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String idempotencyKey,
            @Valid @RequestBody CapturePaymentRequest request) {
        validateExternalReferenceId(request.referenceId());
        validatePaymentPostings(List.of(
                new PostingAccountSpec(request.clearingAccountId(), PostingDirection.DEBIT),
                new PostingAccountSpec(request.sourceAccountId(), PostingDirection.CREDIT)
        ));
        PostJournalCommand command = new PostJournalCommand(
                request.referenceId(),
                request.description(),
                EntryType.PAYMENT,
                auditHelper.currentActor(),
                List.of(
                        new PostingCommand(request.clearingAccountId(), PostingDirection.DEBIT, request.amountPaise()),
                        new PostingCommand(request.sourceAccountId(), PostingDirection.CREDIT, request.amountPaise())
                )
        );
        AtomicBoolean newlyExecuted = new AtomicBoolean(false);
        ResponseEntity<JsonNode> response = idempotentIngestionService.executeIdempotent(
                idempotencyKey,
                request,
                () -> {
                    newlyExecuted.set(true);
                    return ledgerFacade.postJournalEntry(command);
                }
        );
        if (metrics != null) {
            metrics.recordPaymentCaptured(!newlyExecuted.get());
        }
        return response;
    }

    @PostMapping("/journals/{journalId}/reverse")
    ResponseEntity<JsonNode> reverseJournal(
            @PathVariable UUID journalId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String idempotencyKey,
            @RequestHeader(value = "X-Second-Approver", required = false) @Size(max = 100) String secondApproverHeader,
            @Valid @RequestBody ReverseJournalRequest request) {
        if (!hasAnyRole("ROLE_OPS_CHECKER", "ROLE_SENIOR_CHECKER", "ROLE_ADMIN")) {
            throw new AccessDeniedException("Only OPS_CHECKER, SENIOR_CHECKER, or ADMIN may reverse journals");
        }
        String bodyApprover = normalizeOptionalText(request.approvedBy());
        String headerApprover = normalizeOptionalText(secondApproverHeader);
        if (bodyApprover != null && headerApprover != null && !bodyApprover.equalsIgnoreCase(headerApprover)) {
            throw new BusinessRuleViolationException(
                    "Conflicting second approver between X-Second-Approver header and approvedBy field");
        }
        String secondApprover = bodyApprover != null ? bodyApprover : headerApprover;
        String requestedBy = normalizeOptionalText(request.requestedBy());
        if (requestedBy != null && secondApprover != null && requestedBy.equalsIgnoreCase(secondApprover)) {
            throw new BusinessRuleViolationException(
                    "Reversal requestedBy and approvedBy must be distinct operators");
        }
        Map<String, Object> idempotentPayload = new LinkedHashMap<>();
        idempotentPayload.put("journalId", journalId);
        idempotentPayload.put("reason", request.reason().trim());
        if (secondApprover != null) {
            idempotentPayload.put("secondApprover", secondApprover);
        }
        if (requestedBy != null) {
            idempotentPayload.put("requestedBy", requestedBy);
        }
        return idempotentIngestionService.executeIdempotent(
                idempotencyKey,
                idempotentPayload,
                () -> (secondApprover == null && requestedBy == null)
                        ? ledgerFacade.reverseJournal(journalId, request.reason(), idempotencyKey)
                        : ledgerFacade.reverseJournal(journalId, request.reason(), idempotencyKey, secondApprover)
        );
    }

    private static String normalizeOptionalText(String value) {
        return (value != null && !value.isBlank()) ? value.trim() : null;
    }

    private void validatePaymentPostings(List<PostingAccountSpec> postings) {
        for (PostingAccountSpec posting : postings) {
            AccountView account = ledgerFacade.getAccount(posting.accountId());
            if (account == null) {
                continue;
            }
            AccountType type = account.accountType();
            boolean allowed = posting.direction() == PostingDirection.DEBIT
                    ? type == AccountType.ASSET
                    : type == AccountType.LIABILITY || type == AccountType.REVENUE;
            if (!allowed) {
                throw new BusinessRuleViolationException(
                        "PAYMENT " + posting.direction() + " posting cannot target " + type + " account " + account.code());
            }
        }
    }

    private static void validateExternalReferenceId(String referenceId) {
        if (referenceId == null) {
            return;
        }
        String normalized = referenceId.trim().toUpperCase(Locale.ROOT);
        if (normalized.startsWith("ADJ-") || normalized.startsWith("REV-")) {
            throw new BusinessRuleViolationException(
                    "External ingestion referenceId cannot use reserved governance prefix 'ADJ-' or 'REV-'");
        }
    }

    private record PostingAccountSpec(UUID accountId, PostingDirection direction) {
    }

    private static boolean hasAnyRole(String... expectedRoles) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        return auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(authority -> {
                    for (String expected : expectedRoles) {
                        if (expected.equals(authority)) {
                            return true;
                        }
                    }
                    return false;
                });
    }
}
