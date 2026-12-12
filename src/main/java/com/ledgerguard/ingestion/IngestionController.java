package com.ledgerguard.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.util.List;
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
        if (request.entryType() != EntryType.PAYMENT) {
            if (!hasAnyRole("ROLE_ADMIN") && hasAnyRole("ROLE_INGESTION")) {
                throw new AccessDeniedException(
                        "INGESTION principals may only post PAYMENT journals via /api/v1/journals");
            }
            throw new BusinessRuleViolationException(
                    "Direct " + request.entryType()
                            + " posting via /api/v1/journals is blocked; reversals require /api/v1/journals/{id}/reverse and adjustments/fees/settlements require Four-Eyes Maker-Checker /api/v1/approvals");
        }
        validateIngestionPostings(request.postings().stream()
                .map(CreateJournalRequest.PostingRequest::accountId)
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
        validateIngestionPostings(List.of(request.clearingAccountId(), request.sourceAccountId()));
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
            @Valid @RequestBody ReverseJournalRequest request) {
        if (!hasAnyRole("ROLE_OPS_CHECKER", "ROLE_SENIOR_CHECKER", "ROLE_ADMIN")) {
            throw new AccessDeniedException("Only OPS_CHECKER, SENIOR_CHECKER, or ADMIN may reverse journals");
        }
        return idempotentIngestionService.executeIdempotent(
                idempotencyKey,
                Map.of("journalId", journalId, "reason", request.reason().trim()),
                () -> ledgerFacade.reverseJournal(journalId, request.reason(), idempotencyKey)
        );
    }

    private void validateIngestionPostings(List<UUID> accountIds) {
        if (hasAnyRole("ROLE_INGESTION") && !hasAnyRole("ROLE_ADMIN")) {
            for (UUID accountId : accountIds.stream().distinct().toList()) {
                AccountView account = ledgerFacade.getAccount(accountId);
                if (account != null && account.accountType() == AccountType.EQUITY) {
                    throw new BusinessRuleViolationException(
                            "INGESTION callers cannot post PAYMENT journals touching EQUITY capital accounts");
                }
            }
        }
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
