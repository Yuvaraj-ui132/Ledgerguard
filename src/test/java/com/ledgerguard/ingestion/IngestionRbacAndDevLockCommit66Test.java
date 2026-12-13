package com.ledgerguard.ingestion;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalEntryResponse;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.ledger.ReversalRequestStatus;
import com.ledgerguard.ledger.ReversalRequestView;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import com.ledgerguard.shared.CorrelationIdFilter;
import com.ledgerguard.shared.GlobalExceptionHandler;
import com.ledgerguard.shared.JwtTokenService;
import com.ledgerguard.shared.LedgerGuardMetrics;
import com.ledgerguard.shared.SecurityConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(classes = IngestionRbacAndDevLockCommit66Test.IngestionTestConfig.class)
class IngestionRbacAndDevLockCommit66Test {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private CorrelationIdFilter correlationIdFilter;

    @Autowired
    private LedgerFacade ledgerFacade;

    @Autowired
    private IdempotentIngestionService idempotentIngestionService;

    @Autowired
    private ObjectMapper objectMapper;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(correlationIdFilter)
                .apply(springSecurity())
                .build();

        reset(ledgerFacade, idempotentIngestionService);
        when(idempotentIngestionService.executeIdempotent(anyString(), any(), any()))
                .thenAnswer(inv -> {
                    Supplier<?> action = inv.getArgument(2);
                    return ResponseEntity.status(HttpStatus.CREATED)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(objectMapper.valueToTree(action.get()));
                });
    }

    @Test
    void ingestionRoleRestrictedToPaymentPostingsAndBlockedFromAdjustmentsReversalsAndReversalEndpoint() throws Exception {
        UUID debitAccountId = UUID.randomUUID();
        UUID creditAccountId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();

        String ingestionToken = jwtTokenService.issueToken("svc.ingestion", List.of("INGESTION"), 3600L);
        String makerToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
        String adminToken = jwtTokenService.issueToken("admin.dave", List.of("ADMIN"), 3600L);
        String checkerToken = jwtTokenService.issueToken("lead.bob", List.of("OPS_CHECKER"), 3600L);
        String seniorToken = jwtTokenService.issueToken("senior.priya", List.of("SENIOR_CHECKER"), 3600L);

        // 1. INGESTION attempting non-PAYMENT entry types -> 403 Forbidden without ledger mutation
        for (String forbiddenType : List.of("ADJUSTMENT", "REVERSAL", "SETTLEMENT", "FEE")) {
            mockMvc.perform(post("/api/v1/journals")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                            .header("Idempotency-Key", "ing-forbid-" + forbiddenType)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "referenceId": "FORBID-%s",
                                      "description": "Unauthorized entry type",
                                      "entryType": "%s",
                                      "postings": [
                                        {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                        {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                      ]
                                    }
                                    """.formatted(forbiddenType, forbiddenType, debitAccountId, creditAccountId)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.status").value(403));
        }
        verifyNoInteractions(ledgerFacade);

        // 2. INGESTION calling POST /api/v1/journals/{id}/reverse -> 403 Forbidden
        mockMvc.perform(post("/api/v1/journals/{id}/reverse", journalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "rev-ing-403")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason": "Service account must not reverse"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        verifyNoInteractions(ledgerFacade);

        // 3. INGESTION posting EntryType.PAYMENT -> 201 Created
        when(ledgerFacade.postJournalEntry(any(PostJournalCommand.class))).thenReturn(new PostedJournalResult(
                journalId, "PAY-OK-1", EntryType.PAYMENT, Instant.now(), List.of()
        ));
        mockMvc.perform(post("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "pay-ok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "PAY-OK-1",
                                  "description": "Valid payment",
                                  "entryType": "PAYMENT",
                                  "postings": [
                                    {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                    {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                  ]
                                }
                                """.formatted(debitAccountId, creditAccountId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entryType").value("PAYMENT"));

        // 4. Cross-currency domain violation propagates as 422 Unprocessable Entity
        when(ledgerFacade.postJournalEntry(any(PostJournalCommand.class)))
                .thenThrow(new BusinessRuleViolationException("Cross-currency journal rejected"));
        mockMvc.perform(post("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "pay-curr-422")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "PAY-CURR-422",
                                  "description": "Cross currency test",
                                  "entryType": "PAYMENT",
                                  "currency": "USD",
                                  "postings": [
                                    {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000, "currency": "INR"},
                                    {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000, "currency": "USD"}
                                  ]
                                }
                                """.formatted(debitAccountId, creditAccountId)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        // 5. Direct non-PAYMENT entryType posting via /api/v1/journals is blocked even for ADMIN -> 422
        reset(ledgerFacade);
        for (String blockedType : List.of("ADJUSTMENT", "REVERSAL", "SETTLEMENT", "FEE")) {
            mockMvc.perform(post("/api/v1/journals")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .header("Idempotency-Key", "blocked-admin-" + blockedType)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "referenceId": "BLOCKED-ADMIN-%s",
                                      "description": "Direct non-payment bypass attempt",
                                      "entryType": "%s",
                                      "postings": [
                                        {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                        {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                      ]
                                    }
                                    """.formatted(blockedType, blockedType, debitAccountId, creditAccountId)))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.status").value(422));
        }
        verifyNoInteractions(ledgerFacade);

        // 6. Direct single-call /journals/{id}/reverse is blocked for CHECKER/SENIOR_CHECKER/ADMIN (422) even with spoofed headers
        for (String authorizedToken : List.of(checkerToken, seniorToken)) {
            mockMvc.perform(post("/api/v1/journals/{id}/reverse", journalId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + authorizedToken)
                            .header("Idempotency-Key", "rev-direct-" + UUID.randomUUID())
                            .header("X-Second-Approver", "senior.priya")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"reason": "Attempted bypass", "approvedBy": "senior.priya"}
                                    """))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.status").value(422));
        }

        // 7. Two-step authenticated reversal request + approval RBAC
        UUID requestId = UUID.randomUUID();
        when(ledgerFacade.requestReversal(journalId, "Customer refund"))
                .thenReturn(new ReversalRequestView(
                        requestId, journalId, "PAY-OK-1", EntryType.PAYMENT, "INR",
                        "Customer refund", ReversalRequestStatus.PENDING, "ops.alice", Instant.now(),
                        null, null, null
                ));
        when(ledgerFacade.listReversalRequests(null, 0, 25))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 25), 0));
        when(ledgerFacade.approveReversal(eq(requestId), anyString()))
                .thenReturn(new JournalEntryResponse(
                        UUID.randomUUID(), "REV-2", "Reversal", EntryType.REVERSAL,
                        journalId, "Customer refund", Instant.now(), List.of()
                ));
        when(ledgerFacade.rejectReversal(requestId, "Cancelled by checker"))
                .thenReturn(new ReversalRequestView(
                        requestId, journalId, "PAY-OK-1", EntryType.PAYMENT, "INR",
                        "Customer refund", ReversalRequestStatus.REJECTED, "ops.alice", Instant.now(),
                        "senior.priya", Instant.now(), null
                ));

        // INGESTION cannot create or list reversal requests -> 403
        mockMvc.perform(post("/api/v1/journals/{id}/reversal-requests", journalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason": "Customer refund"}
                                """))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/reversal-requests")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken))
                .andExpect(status().isForbidden());

        // OPS_MAKER can request & list reversal requests -> 201 / 200, but CANNOT approve or reject -> 403
        mockMvc.perform(post("/api/v1/journals/{id}/reversal-requests", journalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason": "Customer refund", "requestedBy": "spoofed.user"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"));

        mockMvc.perform(get("/api/v1/reversal-requests")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", requestId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken)
                        .header("Idempotency-Key", "rev-maker-403"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/reject", requestId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason": "Maker cannot call checker reject endpoint"}
                                """))
                .andExpect(status().isForbidden());

        // OPS_CHECKER / SENIOR_CHECKER / ADMIN can reject -> 200 OK
        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/reject", requestId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + seniorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason": "Cancelled by checker"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        // OPS_CHECKER / SENIOR_CHECKER / ADMIN can approve -> 201 Created
        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", requestId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + seniorToken)
                        .header("Idempotency-Key", "rev-app-ok"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entryType").value("REVERSAL"));
    }

    @Test
    void ingestionRoleBlockedFromEquityCapitalAccountsWhileOperationalPaymentPostingsSucceed() throws Exception {
        UUID assetAccountId = UUID.randomUUID();
        UUID liabilityAccountId = UUID.randomUUID();
        UUID equityAccountId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();

        when(ledgerFacade.getAccount(assetAccountId)).thenReturn(new AccountView(
                assetAccountId, "OP-ASSET", "Settlement Asset", AccountType.ASSET, "INR", 0L, false, Instant.now()
        ));
        when(ledgerFacade.getAccount(liabilityAccountId)).thenReturn(new AccountView(
                liabilityAccountId, "OP-LIAB", "Merchant Payable", AccountType.LIABILITY, "INR", 0L, false, Instant.now()
        ));
        when(ledgerFacade.getAccount(equityAccountId)).thenReturn(new AccountView(
                equityAccountId, "SYS-EQUITY", "Owner Capital Equity", AccountType.EQUITY, "INR", 0L, false, Instant.now()
        ));
        when(ledgerFacade.postJournalEntry(any(PostJournalCommand.class))).thenReturn(new PostedJournalResult(
                journalId, "PAY-OP-1", EntryType.PAYMENT, Instant.now(), List.of()
        ));

        String ingestionToken = jwtTokenService.issueToken("svc.ingestion", List.of("INGESTION"), 3600L);

        // INGESTION debiting LIABILITY on /api/v1/journals -> 422
        mockMvc.perform(post("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "ing-liab-debit-422")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "PAY-LIAB-DEBIT-1",
                                  "description": "Disallowed LIABILITY debit",
                                  "entryType": "PAYMENT",
                                  "postings": [
                                    {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                    {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                  ]
                                }
                                """.formatted(liabilityAccountId, liabilityAccountId)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        // INGESTION touching EQUITY on /api/v1/journals -> 422
        mockMvc.perform(post("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "ing-equity-journal-422")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "PAY-EQUITY-1",
                                  "description": "Unauthorized capital touch",
                                  "entryType": "PAYMENT",
                                  "postings": [
                                    {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                    {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                  ]
                                }
                                """.formatted(assetAccountId, equityAccountId)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        // INGESTION touching EQUITY on /api/v1/payments -> 422
        mockMvc.perform(post("/api/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "ing-equity-pay-422")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "CAP-EQUITY-1",
                                  "sourceAccountId": "%s",
                                  "clearingAccountId": "%s",
                                  "amountPaise": 5000,
                                  "description": "Unauthorized capital capture"
                                }
                                """.formatted(equityAccountId, assetAccountId)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        // Operational ASSET/LIABILITY payment succeeds -> 201 Created
        mockMvc.perform(post("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "ing-op-ok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "PAY-OP-1",
                                  "description": "Operational payment capture",
                                  "entryType": "PAYMENT",
                                  "postings": [
                                    {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                    {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                  ]
                                }
                                """.formatted(assetAccountId, liabilityAccountId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entryType").value("PAYMENT"));

        verify(ledgerFacade).postJournalEntry(any(PostJournalCommand.class));
    }

    @Test
    void enforcesStrictPaymentDebitCreditAccountAllowlistEvenForAdmin() throws Exception {
        UUID assetId = UUID.randomUUID();
        UUID liabilityId = UUID.randomUUID();
        UUID revenueId = UUID.randomUUID();
        UUID expenseId = UUID.randomUUID();
        UUID equityId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();

        when(ledgerFacade.getAccount(assetId)).thenReturn(new AccountView(
                assetId, "ALW-AST", "Clearing Asset", AccountType.ASSET, "INR", 100_000L, false, Instant.now()));
        when(ledgerFacade.getAccount(liabilityId)).thenReturn(new AccountView(
                liabilityId, "ALW-LIAB", "Merchant Payable", AccountType.LIABILITY, "INR", 0L, false, Instant.now()));
        when(ledgerFacade.getAccount(revenueId)).thenReturn(new AccountView(
                revenueId, "ALW-REV", "Fee Revenue", AccountType.REVENUE, "INR", 0L, false, Instant.now()));
        when(ledgerFacade.getAccount(expenseId)).thenReturn(new AccountView(
                expenseId, "ALW-EXP", "Gateway Fee Expense", AccountType.EXPENSE, "INR", 0L, false, Instant.now()));
        when(ledgerFacade.getAccount(equityId)).thenReturn(new AccountView(
                equityId, "ALW-EQ", "Owner Equity", AccountType.EQUITY, "INR", 0L, false, Instant.now()));
        when(ledgerFacade.postJournalEntry(any(PostJournalCommand.class))).thenReturn(new PostedJournalResult(
                journalId, "PAY-REV-OK", EntryType.PAYMENT, Instant.now(), List.of()
        ));

        String adminToken = jwtTokenService.issueToken("admin.dave", List.of("ADMIN"), 3600L);

        // Forbidden debits for ADMIN on PAYMENT: LIABILITY, REVENUE, EXPENSE, EQUITY -> 422
        for (UUID forbiddenDebitId : List.of(liabilityId, revenueId, expenseId, equityId)) {
            mockMvc.perform(post("/api/v1/journals")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .header("Idempotency-Key", "adm-bad-dr-" + forbiddenDebitId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "referenceId": "BAD-DR-%s",
                                      "description": "Disallowed PAYMENT debit account type",
                                      "entryType": "PAYMENT",
                                      "postings": [
                                        {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                        {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                      ]
                                    }
                                    """.formatted(forbiddenDebitId, forbiddenDebitId, revenueId)))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.status").value(422));
        }

        // Forbidden credits for ADMIN on PAYMENT: ASSET, EQUITY, EXPENSE -> 422
        for (UUID forbiddenCreditId : List.of(assetId, equityId, expenseId)) {
            mockMvc.perform(post("/api/v1/journals")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .header("Idempotency-Key", "adm-bad-cr-" + forbiddenCreditId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "referenceId": "BAD-CR-%s",
                                      "description": "Disallowed PAYMENT credit account type",
                                      "entryType": "PAYMENT",
                                      "postings": [
                                        {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                        {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                      ]
                                    }
                                    """.formatted(forbiddenCreditId, assetId, forbiddenCreditId)))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.status").value(422));
        }

        verify(ledgerFacade, org.mockito.Mockito.never()).postJournalEntry(any(PostJournalCommand.class));

        // Valid ADMIN PAYMENT: DEBIT ASSET -> CREDIT REVENUE -> 201 Created
        mockMvc.perform(post("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .header("Idempotency-Key", "adm-ok-rev-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "PAY-REV-OK",
                                  "description": "Gateway fee revenue capture",
                                  "entryType": "PAYMENT",
                                  "postings": [
                                    {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                    {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                  ]
                                }
                                """.formatted(assetId, revenueId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entryType").value("PAYMENT"));
    }

    @Test
    void ingestionRoleCannotCreateAccountsOrOverdraftsWhileMakerCheckerAdminCan() throws Exception {
        String ingestionToken = jwtTokenService.issueToken("svc.ingestion", List.of("INGESTION"), 3600L);
        String makerToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
        String checkerToken = jwtTokenService.issueToken("lead.bob", List.of("OPS_CHECKER"), 3600L);
        String adminToken = jwtTokenService.issueToken("admin.dave", List.of("ADMIN"), 3600L);

        // INGESTION trying to mint an overdraft-enabled account -> 403 Forbidden
        mockMvc.perform(post("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "ROGUE-OD-1",
                                  "name": "Rogue Overdraft Account",
                                  "accountType": "ASSET",
                                  "currency": "INR",
                                  "allowOverdraft": true
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        verifyNoInteractions(ledgerFacade);

        when(ledgerFacade.createAccount(anyString(), anyString(), any(), anyString(), anyBoolean()))
                .thenReturn(new AccountView(
                        UUID.randomUUID(), "OPS-ACC-1", "Ops Managed", AccountType.ASSET, "INR", 0L, false, Instant.now()
                ));

        for (String authorizedToken : List.of(makerToken, checkerToken, adminToken)) {
            mockMvc.perform(post("/api/v1/accounts")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + authorizedToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "code": "OPS-ACC-1",
                                      "name": "Ops Managed",
                                      "accountType": "ASSET",
                                      "currency": "INR",
                                      "allowOverdraft": false
                                    }
                                    """))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.code").value("OPS-ACC-1"));
        }
    }

    @Test
    void onlyAdminMayCreateAccountWithAllowOverdraftTrue() throws Exception {
        String makerToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
        String checkerToken = jwtTokenService.issueToken("lead.bob", List.of("OPS_CHECKER"), 3600L);
        String seniorCheckerToken = jwtTokenService.issueToken("lead.carol", List.of("SENIOR_CHECKER"), 3600L);
        String auditorToken = jwtTokenService.issueToken("audit.erin", List.of("AUDITOR"), 3600L);
        String adminToken = jwtTokenService.issueToken("admin.dave", List.of("ADMIN"), 3600L);

        for (String nonAdminToken : List.of(makerToken, checkerToken, seniorCheckerToken, auditorToken)) {
            mockMvc.perform(post("/api/v1/accounts")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + nonAdminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "code": "NONADMIN-OD-1",
                                      "name": "Unauthorized Overdraft",
                                      "accountType": "ASSET",
                                      "currency": "INR",
                                      "allowOverdraft": true
                                    }
                                    """))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.status").value(403));
        }
        verifyNoInteractions(ledgerFacade);

        when(ledgerFacade.createAccount("ADMIN-OD-1", "Admin Overdraft", AccountType.ASSET, "INR", true))
                .thenReturn(new AccountView(
                        UUID.randomUUID(), "ADMIN-OD-1", "Admin Overdraft", AccountType.ASSET, "INR", 0L, true, Instant.now()
                ));

        mockMvc.perform(post("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "ADMIN-OD-1",
                                  "name": "Admin Overdraft",
                                  "accountType": "ASSET",
                                  "currency": "INR",
                                  "allowOverdraft": true
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("ADMIN-OD-1"))
                .andExpect(jsonPath("$.allowOverdraft").value(true));
    }

    @Test
    void devDemoControllerAndSeederDisabledUnderCloudProdAndUnsetProfiles() {
        WebApplicationContextRunner runner = new WebApplicationContextRunner()
                .withUserConfiguration(DemoBeanRegistrationConfig.class);

        for (String[] profiles : new String[][]{{"cloud"}, {"prod"}, {}}) {
            WebApplicationContextRunner scoped = profiles.length == 0
                    ? runner
                    : runner.withPropertyValues("spring.profiles.active=" + String.join(",", profiles));
            scoped.run(ctx -> {
                assertThat(ctx).doesNotHaveBean(DevDemoController.class);
                assertThat(ctx).doesNotHaveBean(DemoDataSeederService.class);
            });
        }

        for (String active : new String[]{"local", "dev", "test"}) {
            runner.withPropertyValues("spring.profiles.active=" + active)
                    .run(ctx -> {
                        assertThat(ctx).hasSingleBean(DevDemoController.class);
                        assertThat(ctx).hasSingleBean(DemoDataSeederService.class);
                    });
        }
    }

    @Test
    void rejectsReservedAdjAndRevReferencePrefixesAcrossExternalIngestionEndpoints() throws Exception {
        String ingestionToken = jwtTokenService.issueToken("svc.ingestion", List.of("INGESTION"), 3600L);
        UUID assetId = UUID.randomUUID();
        UUID liabilityId = UUID.randomUUID();

        for (String reservedRef : List.of("ADJ-123", " adj-999 ", "REV-456", "rev-789")) {
            mockMvc.perform(post("/api/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                            .header("Idempotency-Key", "reserved-pay-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "referenceId": "%s",
                                      "sourceAccountId": "%s",
                                      "clearingAccountId": "%s",
                                      "amountPaise": 5000,
                                      "description": "Attempt reserved prefix"
                                    }
                                    """.formatted(reservedRef, liabilityId, assetId)))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.status").value(422))
                    .andExpect(jsonPath("$.detail").value(
                            "External ingestion referenceId cannot use reserved governance prefix 'ADJ-' or 'REV-'"));

            mockMvc.perform(post("/api/v1/journals")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                            .header("Idempotency-Key", "reserved-jrn-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "referenceId": "%s",
                                      "description": "Attempt reserved prefix on journals",
                                      "entryType": "PAYMENT",
                                      "postings": [
                                        {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                        {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                      ]
                                    }
                                    """.formatted(reservedRef, assetId, liabilityId)))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.status").value(422))
                    .andExpect(jsonPath("$.detail").value(
                            "External ingestion referenceId cannot use reserved governance prefix 'ADJ-' or 'REV-'"));
        }

        verifyNoInteractions(ledgerFacade);
    }

    @Test
    void rejectsJournalPostingsOver100AndDescriptionsOver2000AcrossIngestionEndpoints() throws Exception {
        String ingestionToken = jwtTokenService.issueToken("svc.ingestion", List.of("INGESTION"), 3600L);
        UUID assetId = UUID.randomUUID();
        UUID liabilityId = UUID.randomUUID();
        String longDescription = "x".repeat(2_001);

        mockMvc.perform(post("/api/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "limit-pay-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "PAY-DESC-LIMIT",
                                  "sourceAccountId": "%s",
                                  "clearingAccountId": "%s",
                                  "amountPaise": 5000,
                                  "description": "%s"
                                }
                                """.formatted(liabilityId, assetId, longDescription)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(post("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "limit-jrn-desc-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "JRN-DESC-LIMIT",
                                  "description": "%s",
                                  "entryType": "PAYMENT",
                                  "postings": [
                                    {"accountId": "%s", "direction": "DEBIT", "amountPaise": 5000},
                                    {"accountId": "%s", "direction": "CREDIT", "amountPaise": 5000}
                                  ]
                                }
                                """.formatted(longDescription, assetId, liabilityId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        StringBuilder postingsJson = new StringBuilder("[");
        for (int i = 0; i < 101; i++) {
            if (i > 0) {
                postingsJson.append(',');
            }
            String direction = i < 100 ? "DEBIT" : "CREDIT";
            long amount = i < 100 ? 10L : 1_000L;
            postingsJson.append("""
                    {"accountId":"%s","direction":"%s","amountPaise":%d}
                    """.formatted(UUID.randomUUID(), direction, amount));
        }
        postingsJson.append(']');

        mockMvc.perform(post("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "limit-jrn-post-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "referenceId": "JRN-POST-LIMIT",
                                  "description": "Over postings limit",
                                  "entryType": "PAYMENT",
                                  "postings": %s
                                }
                                """.formatted(postingsJson)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        verifyNoInteractions(ledgerFacade);
    }

    @Configuration
    @EnableWebMvc
    @Import({
            SecurityConfig.class,
            GlobalExceptionHandler.class,
            CorrelationIdFilter.class,
            IngestionController.class
    })
    static class IngestionTestConfig {

        @Bean
        static PropertySourcesPlaceholderConfigurer propertySourcesPlaceholderConfigurer() {
            return new PropertySourcesPlaceholderConfigurer();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        JwtTokenService jwtTokenService(ObjectMapper objectMapper) {
            return new JwtTokenService(
                    "ledgerguard-test-hmac-sha256-secret-key-at-least-32-bytes",
                    "ledgerguard",
                    objectMapper
            );
        }

        @Bean
        LedgerFacade ledgerFacade() {
            return mock(LedgerFacade.class);
        }

        @Bean
        IdempotentIngestionService idempotentIngestionService() {
            return mock(IdempotentIngestionService.class);
        }

        @Bean
        AuditHelper auditHelper() {
            return new AuditHelper();
        }

        @Bean
        LedgerGuardMetrics ledgerGuardMetrics() {
            return new LedgerGuardMetrics(new SimpleMeterRegistry());
        }
    }

    @Configuration
    @Import({DevDemoController.class, DemoDataSeederService.class})
    static class DemoBeanRegistrationConfig {

        @Bean
        LedgerFacade ledgerFacade() {
            return mock(LedgerFacade.class);
        }

        @Bean
        IdempotentIngestionService idempotentIngestionService() {
            return mock(IdempotentIngestionService.class);
        }

        @Bean
        IdempotencyKeyRepository idempotencyKeyRepository() {
            return mock(IdempotencyKeyRepository.class);
        }

        @Bean
        AuditHelper auditHelper() {
            return new AuditHelper();
        }
    }
}
