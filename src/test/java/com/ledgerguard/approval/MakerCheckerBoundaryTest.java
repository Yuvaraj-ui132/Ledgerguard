package com.ledgerguard.approval;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalReversedEvent;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import com.ledgerguard.shared.ConflictException;
import com.ledgerguard.shared.CorrelationIdFilter;
import com.ledgerguard.shared.GlobalExceptionHandler;
import com.ledgerguard.shared.JwtTokenService;
import com.ledgerguard.shared.LedgerGuardMetrics;
import com.ledgerguard.shared.SecurityConfig;
import com.ledgerguard.triage.BreakMemoryRecorder;
import com.ledgerguard.triage.BreakTriageProposalView;
import com.ledgerguard.triage.GuardrailStatus;
import com.ledgerguard.triage.ProposedAction;
import com.ledgerguard.triage.TriageFacade;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(classes = MakerCheckerBoundaryTest.TestSecurityConfig.class)
class MakerCheckerBoundaryTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private CorrelationIdFilter correlationIdFilter;

    @Autowired
    private ApprovalFacade webApprovalFacade;

    private MockMvc mockMvc;

    private AdjustmentApprovalRepository approvalRepository;
    private TriageFacade triageFacade;
    private BreakMemoryRecorder breakMemoryRecorder;
    private ReconciliationFacade reconciliationFacade;
    private LedgerFacade ledgerFacade;
    private OutboxPublisher outboxPublisher;
    private AuditRecorder auditRecorder;
    private SimpleMeterRegistry meterRegistry;
    private ApprovalService approvalService;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(correlationIdFilter)
                .apply(springSecurity())
                .build();

        approvalRepository = mock(AdjustmentApprovalRepository.class);
        triageFacade = mock(TriageFacade.class);
        breakMemoryRecorder = mock(BreakMemoryRecorder.class);
        reconciliationFacade = mock(ReconciliationFacade.class);
        ledgerFacade = mock(LedgerFacade.class);
        outboxPublisher = mock(OutboxPublisher.class);
        auditRecorder = mock(AuditRecorder.class);
        meterRegistry = new SimpleMeterRegistry();

        approvalService = new ApprovalService(
                approvalRepository,
                triageFacade,
                breakMemoryRecorder,
                reconciliationFacade,
                ledgerFacade,
                outboxPublisher,
                auditRecorder,
                new AuditHelper(),
                new LedgerGuardMetrics(meterRegistry)
        );
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsSelfApprovalIncludingCaseAndWhitespaceVariantsWithoutPosting() {
        UUID approvalId = UUID.randomUUID();
        AdjustmentApprovalEntity pending = pendingApproval(approvalId, "ops.alice");
        when(approvalRepository.findByIdForUpdate(approvalId)).thenReturn(Optional.of(pending));

        assertThatThrownBy(() -> approvalService.decide(
                approvalId,
                " OPS.ALICE ",
                ApprovalDecision.APPROVE,
                "Attempting normalized self-approval"
        ))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessage("Maker and Checker must be distinct operators");

        verifyNoInteractions(ledgerFacade, outboxPublisher, auditRecorder, breakMemoryRecorder);
    }

    @Test
    void distinctCheckerApprovingValidProposalPostsAdjustmentRecordsAuditAndIncrementsMetric() {
        UUID approvalId = UUID.randomUUID();
        UUID proposalId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();
        UUID debitAccountId = UUID.randomUUID();
        UUID creditAccountId = UUID.randomUUID();
        UUID journalEntryId = UUID.randomUUID();

        AdjustmentApprovalEntity pending = pendingApproval(approvalId, proposalId, breakId, "ops.alice");
        BreakTriageProposalView proposal = validProposal(proposalId, breakId, debitAccountId, creditAccountId);

        when(approvalRepository.findByIdForUpdate(approvalId)).thenReturn(Optional.of(pending));
        when(triageFacade.findProposalById(proposalId)).thenReturn(Optional.of(proposal));
        when(ledgerFacade.postJournalEntry(any())).thenReturn(new PostedJournalResult(
                journalEntryId,
                "ADJ-" + breakId,
                EntryType.ADJUSTMENT,
                Instant.now(),
                List.of()
        ));
        when(approvalRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(reconciliationFacade.getBreak(breakId)).thenReturn(new ReconciliationBreakView(
                breakId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "RAZORPAY_SETTLEMENT",
                "RZP_902",
                24_410L,
                590L,
                "INR",
                Instant.now(),
                "MDR+GST",
                UUID.randomUUID(),
                BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE,
                -590L,
                BreakStatus.RESOLVED,
                Instant.now(),
                Instant.now()
        ));

        AdjustmentApprovalView result = approvalService.decide(
                approvalId,
                "lead.bob",
                ApprovalDecision.APPROVE,
                "Verified against settlement advice"
        );

        assertThat(result.status()).isEqualTo(ApprovalStatus.APPROVED_AND_POSTED);
        assertThat(result.checkerUserId()).isEqualTo("lead.bob");
        assertThat(result.postedJournalEntryId()).isEqualTo(journalEntryId);

        ArgumentCaptor<PostJournalCommand> commandCaptor = ArgumentCaptor.forClass(PostJournalCommand.class);
        verify(ledgerFacade).postJournalEntry(commandCaptor.capture());
        PostJournalCommand postedCommand = commandCaptor.getValue();
        assertThat(postedCommand.entryType()).isEqualTo(EntryType.ADJUSTMENT);
        assertThat(postedCommand.createdBy()).isEqualTo("lead.bob");
        assertThat(postedCommand.postings()).hasSize(2);
        assertThat(postedCommand.postings().get(0).direction()).isEqualTo(PostingDirection.DEBIT);
        assertThat(postedCommand.postings().get(0).amountPaise()).isEqualTo(590L);
        assertThat(postedCommand.postings().get(1).direction()).isEqualTo(PostingDirection.CREDIT);
        assertThat(postedCommand.postings().get(1).amountPaise()).isEqualTo(590L);

        verify(reconciliationFacade).transitionBreakStatus(breakId, BreakStatus.PENDING_APPROVAL, BreakStatus.RESOLVED);
        verify(breakMemoryRecorder).recordApprovedBreakResolution(
                eq(breakId),
                eq("RAZORPAY_SETTLEMENT"),
                eq("AMOUNT_MISMATCH_BEYOND_TOLERANCE"),
                eq("MDR+GST"),
                eq(ProposedAction.POST_FEE_ADJUSTMENT),
                eq(debitAccountId),
                eq(creditAccountId),
                any()
        );
        verify(outboxPublisher).enqueue(eq("ADJUSTMENT_APPROVAL"), eq(approvalId), eq("BreakAdjustmentApproved"), any());
        verify(auditRecorder).recordEvent(eq("APPROVAL_DECIDED"), eq("ADJUSTMENT_APPROVAL"), eq(approvalId), any());

        assertThat(meterRegistry.get("ledgerguard.approvals.decisions")
                .tag("decision", "APPROVE")
                .counter()
                .count()).isEqualTo(1.0);
    }

    @Test
    void distinctCheckerRejectingProposalTransitionsWithoutPostingAndRequiresReason() {
        UUID approvalId = UUID.randomUUID();
        UUID proposalId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();
        AdjustmentApprovalEntity pending = pendingApproval(approvalId, proposalId, breakId, "ops.alice");

        when(approvalRepository.findByIdForUpdate(approvalId)).thenReturn(Optional.of(pending));
        when(triageFacade.findProposalById(proposalId))
                .thenReturn(Optional.of(validProposal(proposalId, breakId, UUID.randomUUID(), UUID.randomUUID())));
        when(approvalRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        assertThatThrownBy(() -> approvalService.decide(approvalId, "lead.bob", ApprovalDecision.REJECT, "   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("checkerComment must not be blank");

        AdjustmentApprovalView rejected = approvalService.decide(
                approvalId,
                "lead.bob",
                ApprovalDecision.REJECT,
                "Duplicate dispute reference; escalate to gateway"
        );

        assertThat(rejected.status()).isEqualTo(ApprovalStatus.REJECTED);
        assertThat(rejected.postedJournalEntryId()).isNull();
        verifyNoInteractions(ledgerFacade, outboxPublisher, breakMemoryRecorder);
        verify(reconciliationFacade).transitionBreakStatus(breakId, BreakStatus.PENDING_APPROVAL, BreakStatus.AI_TRIAGED);
        verify(auditRecorder).recordEvent(eq("APPROVAL_DECIDED"), eq("ADJUSTMENT_APPROVAL"), eq(approvalId), any());
        assertThat(meterRegistry.get("ledgerguard.approvals.decisions")
                .tag("decision", "REJECT")
                .counter()
                .count()).isEqualTo(1.0);
    }

    @Test
    void rejectsReDecidingAlreadyApprovedOrRejectedApprovalWithConflict() {
        UUID approvedId = UUID.randomUUID();
        AdjustmentApprovalEntity approved = pendingApproval(approvedId, "ops.alice");
        approved.setStatus(ApprovalStatus.APPROVED_AND_POSTED);
        when(approvalRepository.findByIdForUpdate(approvedId)).thenReturn(Optional.of(approved));

        assertThatThrownBy(() -> approvalService.decide(approvedId, "lead.bob", ApprovalDecision.REJECT, "Late cancel"))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("APPROVED_AND_POSTED");

        UUID rejectedId = UUID.randomUUID();
        AdjustmentApprovalEntity rejected = pendingApproval(rejectedId, "ops.alice");
        rejected.setStatus(ApprovalStatus.REJECTED);
        when(approvalRepository.findByIdForUpdate(rejectedId)).thenReturn(Optional.of(rejected));

        assertThatThrownBy(() -> approvalService.decide(rejectedId, "lead.bob", ApprovalDecision.APPROVE, "Late retry"))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("REJECTED");

        verifyNoInteractions(ledgerFacade, outboxPublisher, auditRecorder, breakMemoryRecorder);
    }

    @Test
    void enforcesRbacAndRfc9457ErrorResponsesOnDecisionEndpoint() throws Exception {
        UUID approvalId = UUID.randomUUID();
        String decisionJson = """
                {
                  "decision": "APPROVE",
                  "checkerComment": "Verified"
                }
                """;

        // Unauthenticated -> 401
        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "apr-unauth-401")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decisionJson))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.correlationId").value("apr-unauth-401"));

        // OPS_MAKER -> 403
        String makerToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "apr-maker-403")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decisionJson))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.correlationId").value("apr-maker-403"));

        // OPS_CHECKER with BusinessRuleViolation (self-approval) -> 422
        String checkerToken = jwtTokenService.issueToken("lead.bob", List.of("OPS_CHECKER"), 3600L);
        doThrow(new BusinessRuleViolationException("Maker and Checker must be distinct operators"))
                .when(webApprovalFacade)
                .decide(approvalId, "lead.bob", ApprovalDecision.APPROVE, "Verified");

        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + checkerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "apr-sod-422")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decisionJson))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.detail").value("Maker and Checker must be distinct operators"))
                .andExpect(jsonPath("$.correlationId").value("apr-sod-422"));

        // OPS_CHECKER with Conflict (terminal state) -> 409
        doThrow(new ConflictException("Approval is already in terminal status REJECTED"))
                .when(webApprovalFacade)
                .decide(approvalId, "lead.bob", ApprovalDecision.APPROVE, "Verified");

        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + checkerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "apr-term-409")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decisionJson))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.correlationId").value("apr-term-409"));
    }

    @Test
    void standardOpsCheckerCannotApproveRequiresSeniorApprovalProposal() {
        UUID approvalId = UUID.randomUUID();
        UUID proposalId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();
        UUID debitAccountId = UUID.randomUUID();
        UUID creditAccountId = UUID.randomUUID();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "lead.bob",
                        "N/A",
                        List.of(new SimpleGrantedAuthority("ROLE_OPS_CHECKER"))
                )
        );

        AdjustmentApprovalEntity pending = pendingApproval(approvalId, proposalId, breakId, "ops.alice");
        BreakTriageProposalView seniorProposal = seniorApprovalProposal(proposalId, breakId, debitAccountId, creditAccountId);

        when(approvalRepository.findByIdForUpdate(approvalId)).thenReturn(Optional.of(pending));
        when(triageFacade.findProposalById(proposalId)).thenReturn(Optional.of(seniorProposal));

        assertThatThrownBy(() -> approvalService.decide(
                approvalId,
                "lead.bob",
                ApprovalDecision.APPROVE,
                "Trying to self-escalate senior threshold"
        ))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("SENIOR_CHECKER");

        verifyNoInteractions(ledgerFacade, outboxPublisher, auditRecorder, breakMemoryRecorder);
    }

    @Test
    void seniorCheckerAndAdminCanApproveRequiresSeniorApprovalProposal() {
        for (String role : List.of("ROLE_SENIOR_CHECKER", "ROLE_ADMIN")) {
            UUID approvalId = UUID.randomUUID();
            UUID proposalId = UUID.randomUUID();
            UUID breakId = UUID.randomUUID();
            UUID debitAccountId = UUID.randomUUID();
            UUID creditAccountId = UUID.randomUUID();
            UUID journalEntryId = UUID.randomUUID();

            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            "senior.priya",
                            "N/A",
                            List.of(new SimpleGrantedAuthority(role))
                    )
            );

            AdjustmentApprovalEntity pending = pendingApproval(approvalId, proposalId, breakId, "ops.alice");
            BreakTriageProposalView seniorProposal = seniorApprovalProposal(
                    proposalId, breakId, debitAccountId, creditAccountId);

            when(approvalRepository.findByIdForUpdate(approvalId)).thenReturn(Optional.of(pending));
            when(triageFacade.findProposalById(proposalId)).thenReturn(Optional.of(seniorProposal));
            when(ledgerFacade.postJournalEntry(any())).thenReturn(new PostedJournalResult(
                    journalEntryId, "ADJ-" + breakId, EntryType.ADJUSTMENT, Instant.now(), List.of()
            ));
            when(approvalRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(reconciliationFacade.getBreak(breakId)).thenReturn(new ReconciliationBreakView(
                    breakId, UUID.randomUUID(), UUID.randomUUID(), "RAZORPAY", "RZP_SENIOR_1",
                    600_000L, 0L, "INR", Instant.now(), "High value fee variance", journalEntryId,
                    BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE, -600_000L, BreakStatus.RESOLVED,
                    Instant.now(), Instant.now()
            ));

            AdjustmentApprovalView result = approvalService.decide(
                    approvalId,
                    "senior.priya",
                    ApprovalDecision.APPROVE,
                    "Approved by " + role
            );

            assertThat(result.status()).isEqualTo(ApprovalStatus.APPROVED_AND_POSTED);
            assertThat(result.postedJournalEntryId()).isEqualTo(journalEntryId);
        }
    }

    @Test
    void webSecurityPermitsSeniorCheckerJwtAndMapsAccessDeniedTo403() throws Exception {
        UUID approvalId = UUID.randomUUID();
        String decisionJson = """
                {
                  "decision": "APPROVE",
                  "checkerComment": "Senior verification complete"
                }
                """;

        String seniorToken = jwtTokenService.issueToken("senior.priya", List.of("SENIOR_CHECKER"), 3600L);
        when(webApprovalFacade.decide(approvalId, "senior.priya", ApprovalDecision.APPROVE, "Senior verification complete"))
                .thenReturn(new AdjustmentApprovalView(
                        approvalId, UUID.randomUUID(), UUID.randomUUID(),
                        "ops.alice", "Maker note", "senior.priya", "Senior verification complete",
                        ApprovalStatus.APPROVED_AND_POSTED, UUID.randomUUID(), Instant.now(), Instant.now()
                ));

        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + seniorToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "apr-senior-200")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decisionJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED_AND_POSTED"));

        String checkerToken = jwtTokenService.issueToken("lead.bob", List.of("OPS_CHECKER"), 3600L);
        doThrow(new AccessDeniedException("Proposals marked REQUIRES_SENIOR_APPROVAL require SENIOR_CHECKER or ADMIN role"))
                .when(webApprovalFacade)
                .decide(approvalId, "lead.bob", ApprovalDecision.APPROVE, "Senior verification complete");

        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + checkerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "apr-senior-403")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decisionJson))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.correlationId").value("apr-senior-403"));
    }

    @Test
    void rejectsDuplicateSettlementBookingAndCrossCurrencyAdjustmentsOnSubmitAndApprove() {
        UUID approvalId = UUID.randomUUID();
        UUID proposalId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();
        UUID debitAccountId = UUID.randomUUID();
        UUID creditAccountId = UUID.randomUUID();

        BreakTriageProposalView proposal = validProposal(proposalId, breakId, debitAccountId, creditAccountId);
        when(triageFacade.findProposalById(proposalId)).thenReturn(Optional.of(proposal));

        // 1. Duplicate pending/approved approval for same break -> 422 on submitForApproval
        when(approvalRepository.existsByProposalId(proposalId)).thenReturn(false);
        when(approvalRepository.existsByBreakIdAndStatusIn(
                eq(breakId),
                eq(List.of(ApprovalStatus.PENDING_CHECKER, ApprovalStatus.APPROVED_AND_POSTED))))
                .thenReturn(true);

        assertThatThrownBy(() -> approvalService.submitForApproval(proposalId, "ops.alice", "Duplicate attempt"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("already pending or approved");

        // 2. Duplicate settlement break (same provider + externalReference already resolved/pending) -> 422 on submitForApproval
        when(approvalRepository.existsByBreakIdAndStatusIn(eq(breakId), anyList())).thenReturn(false);
        ReconciliationBreakView usdOpenBreak = new ReconciliationBreakView(
                breakId, UUID.randomUUID(), UUID.randomUUID(), "STRIPE_US", "STR-USD-01",
                10_000L, 0L, "USD", Instant.now(), "USD settlement fee",
                UUID.randomUUID(), BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE, -590L, BreakStatus.AI_TRIAGED,
                Instant.now(), null);
        when(reconciliationFacade.findBreakById(breakId)).thenReturn(Optional.of(usdOpenBreak));
        when(reconciliationFacade.hasSettledOrPendingDuplicate(breakId, "STRIPE_US", "STR-USD-01")).thenReturn(true);

        assertThatThrownBy(() -> approvalService.submitForApproval(proposalId, "ops.alice", "Duplicate provider/ref"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("already resolved, settled, or pending");

        // 3. Cross-currency break (USD break vs INR account) -> 422 on submitForApproval AND decide(APPROVE)
        when(reconciliationFacade.hasSettledOrPendingDuplicate(breakId, "STRIPE_US", "STR-USD-01")).thenReturn(false);
        when(ledgerFacade.getAccount(debitAccountId)).thenReturn(new com.ledgerguard.ledger.AccountView(
                debitAccountId, "EXP-INR", "Fee Expense INR",
                com.ledgerguard.ledger.AccountType.EXPENSE, "INR", 0L, false, Instant.now()));
        when(ledgerFacade.getAccount(creditAccountId)).thenReturn(new com.ledgerguard.ledger.AccountView(
                creditAccountId, "CLR-USD", "Clearing USD",
                com.ledgerguard.ledger.AccountType.ASSET, "USD", 100_000L, false, Instant.now()));

        assertThatThrownBy(() -> approvalService.submitForApproval(proposalId, "ops.alice", "Wrong currency leg"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Cross-currency adjustment rejected");

        AdjustmentApprovalEntity pending = pendingApproval(approvalId, proposalId, breakId, "ops.alice");
        when(approvalRepository.findByIdForUpdate(approvalId)).thenReturn(Optional.of(pending));
        when(approvalRepository.existsOtherByBreakIdAndStatusIn(eq(breakId), eq(approvalId), anyList())).thenReturn(false);

        assertThatThrownBy(() -> approvalService.decide(approvalId, "lead.bob", ApprovalDecision.APPROVE, "Approve anyway"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Cross-currency adjustment rejected");

        // 4. Duplicate settlement flagged at approval execution time -> 422
        when(ledgerFacade.getAccount(debitAccountId)).thenReturn(new com.ledgerguard.ledger.AccountView(
                debitAccountId, "EXP-USD", "Fee Expense USD",
                com.ledgerguard.ledger.AccountType.EXPENSE, "USD", 0L, false, Instant.now()));
        when(reconciliationFacade.hasSettledOrPendingDuplicate(breakId, "STRIPE_US", "STR-USD-01")).thenReturn(true);

        assertThatThrownBy(() -> approvalService.decide(approvalId, "lead.bob", ApprovalDecision.APPROVE, "Double book"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("already resolved, settled, or pending");

        verify(ledgerFacade, org.mockito.Mockito.never()).postJournalEntry(any());
    }

    @Test
    void supersedesApprovalAuditsEventInvalidatesMemoryReopensBreakAndNumbersSubsequentAdjustment() {
        UUID approvalId = UUID.randomUUID();
        UUID proposalId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();
        UUID originalJournalId = UUID.randomUUID();
        UUID reversalJournalId = UUID.randomUUID();

        AdjustmentApprovalEntity postedApproval = pendingApproval(approvalId, proposalId, breakId, "ops.alice");
        postedApproval.setStatus(ApprovalStatus.APPROVED_AND_POSTED);
        postedApproval.setPostedJournalEntryId(originalJournalId);
        postedApproval.setCheckerUserId("lead.bob");
        postedApproval.setDecidedAt(Instant.now().minusSeconds(60));

        when(approvalRepository.findByPostedJournalEntryIdAndStatus(
                originalJournalId, ApprovalStatus.APPROVED_AND_POSTED))
                .thenReturn(List.of(postedApproval));
        when(approvalRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        approvalService.onJournalReversed(new JournalReversedEvent(
                originalJournalId,
                reversalJournalId,
                "ADJ-" + breakId,
                EntryType.ADJUSTMENT,
                "Reversed mistaken adjustment",
                Instant.now()
        ));

        assertThat(postedApproval.getStatus()).isEqualTo(ApprovalStatus.SUPERSEDED);
        verify(approvalRepository).save(postedApproval);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> auditPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(auditRecorder).recordEvent(
                eq("APPROVAL_SUPERSEDED"),
                eq("ADJUSTMENT_APPROVAL"),
                eq(approvalId),
                auditPayloadCaptor.capture()
        );
        assertThat(auditPayloadCaptor.getValue())
                .containsEntry("approvalId", approvalId)
                .containsEntry("breakId", breakId)
                .containsEntry("originalJournalId", originalJournalId)
                .containsEntry("reversalJournalId", reversalJournalId)
                .containsEntry("newStatus", "SUPERSEDED");

        verify(breakMemoryRecorder).invalidatePrecedentForBreak(breakId);
        verify(reconciliationFacade).reopenBreakFromReversedAdjustment(
                breakId,
                originalJournalId,
                reversalJournalId,
                "Reversed mistaken adjustment"
        );

        // Next approval for the same break must use distinct sequential reference ADJ-<breakId>-2
        UUID secondApprovalId = UUID.randomUUID();
        UUID secondProposalId = UUID.randomUUID();
        UUID debitAccountId = UUID.randomUUID();
        UUID creditAccountId = UUID.randomUUID();
        AdjustmentApprovalEntity secondPending = pendingApproval(secondApprovalId, secondProposalId, breakId, "ops.alice");
        BreakTriageProposalView proposal = validProposal(secondProposalId, breakId, debitAccountId, creditAccountId);

        when(approvalRepository.findByIdForUpdate(secondApprovalId)).thenReturn(Optional.of(secondPending));
        when(approvalRepository.existsOtherByBreakIdAndStatusIn(eq(breakId), eq(secondApprovalId), anyList()))
                .thenReturn(false);
        when(approvalRepository.countByBreakIdAndStatus(breakId, ApprovalStatus.SUPERSEDED)).thenReturn(1);
        when(triageFacade.findProposalById(secondProposalId)).thenReturn(Optional.of(proposal));
        ReconciliationBreakView breakView = new ReconciliationBreakView(
                breakId, UUID.randomUUID(), UUID.randomUUID(), "RAZORPAY", "RZP-REOPEN-2",
                590L, 0L, "INR", Instant.now().minusSeconds(600), "RAZORPAY FEE", null,
                BreakReason.MISSING_INTERNAL_ENTRY, 590L, BreakStatus.PENDING_APPROVAL, Instant.now(), null
        );
        when(reconciliationFacade.findBreakById(breakId)).thenReturn(Optional.of(breakView));
        when(reconciliationFacade.getBreak(breakId)).thenReturn(breakView);
        when(ledgerFacade.getAccount(debitAccountId)).thenReturn(new com.ledgerguard.ledger.AccountView(
                debitAccountId, "EXP", "Expense", com.ledgerguard.ledger.AccountType.EXPENSE, "INR", 0L, false, Instant.now()));
        when(ledgerFacade.getAccount(creditAccountId)).thenReturn(new com.ledgerguard.ledger.AccountView(
                creditAccountId, "CLR", "Clearing", com.ledgerguard.ledger.AccountType.ASSET, "INR", 10_000L, false, Instant.now()));
        when(ledgerFacade.postJournalEntry(any())).thenReturn(new PostedJournalResult(
                UUID.randomUUID(), "ADJ-" + breakId + "-2", EntryType.ADJUSTMENT, Instant.now(), List.of()));

        approvalService.decide(secondApprovalId, "lead.bob", ApprovalDecision.APPROVE, "Second corrected adjustment");

        ArgumentCaptor<PostJournalCommand> postCaptor = ArgumentCaptor.forClass(PostJournalCommand.class);
        verify(ledgerFacade).postJournalEntry(postCaptor.capture());
        assertThat(postCaptor.getValue().referenceId()).isEqualTo("ADJ-" + breakId + "-2");
    }

    @Test
    void propagatesExceptionFromBreakReopenSoTransactionalJournalReversalRollsBackAtomically() {
        UUID approvalId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();
        UUID originalJournalId = UUID.randomUUID();
        UUID reversalJournalId = UUID.randomUUID();

        AdjustmentApprovalEntity postedApproval = pendingApproval(approvalId, UUID.randomUUID(), breakId, "ops.alice");
        postedApproval.setStatus(ApprovalStatus.APPROVED_AND_POSTED);
        postedApproval.setPostedJournalEntryId(originalJournalId);

        when(approvalRepository.findByPostedJournalEntryIdAndStatus(
                originalJournalId, ApprovalStatus.APPROVED_AND_POSTED))
                .thenReturn(List.of(postedApproval));
        when(approvalRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        doThrow(new ConflictException("Simulated break state conflict"))
                .when(reconciliationFacade)
                .reopenBreakFromReversedAdjustment(
                        breakId, originalJournalId, reversalJournalId, "Rollback check");

        assertThatThrownBy(() -> approvalService.onJournalReversed(new JournalReversedEvent(
                originalJournalId,
                reversalJournalId,
                "ADJ-" + breakId,
                EntryType.ADJUSTMENT,
                "Rollback check",
                Instant.now()
        )))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("Simulated break state conflict");
    }

    private BreakTriageProposalView seniorApprovalProposal(
            UUID proposalId,
            UUID breakId,
            UUID debitAccountId,
            UUID creditAccountId) {
        JsonNode emptyEvidence = new ObjectMapper().createObjectNode();
        return new BreakTriageProposalView(
                proposalId,
                breakId,
                ProposedAction.POST_FEE_ADJUSTMENT,
                debitAccountId,
                creditAccountId,
                600_000L,
                new BigDecimal("0.9400"),
                "High value fee variance above senior approval gate",
                emptyEvidence,
                GuardrailStatus.REQUIRES_SENIOR_APPROVAL,
                "Amount exceeds 500000 paise threshold",
                "mock-triage-v1",
                "v1",
                12,
                Instant.now()
        );
    }

    private AdjustmentApprovalEntity pendingApproval(UUID approvalId, String makerUserId) {
        return pendingApproval(approvalId, UUID.randomUUID(), UUID.randomUUID(), makerUserId);
    }

    private AdjustmentApprovalEntity pendingApproval(UUID approvalId, UUID proposalId, UUID breakId, String makerUserId) {
        AdjustmentApprovalEntity entity = new AdjustmentApprovalEntity(
                proposalId,
                breakId,
                makerUserId,
                "Maker verified fee receipt",
                Instant.now()
        );
        ReflectionTestUtils.setField(entity, "id", approvalId);
        return entity;
    }

    private BreakTriageProposalView validProposal(
            UUID proposalId,
            UUID breakId,
            UUID debitAccountId,
            UUID creditAccountId) {
        JsonNode emptyEvidence = new ObjectMapper().createObjectNode();
        return new BreakTriageProposalView(
                proposalId,
                breakId,
                ProposedAction.POST_FEE_ADJUSTMENT,
                debitAccountId,
                creditAccountId,
                590L,
                new BigDecimal("0.9400"),
                "MDR + 18% GST fee adjustment",
                emptyEvidence,
                GuardrailStatus.PASSED,
                "All deterministic policy guardrails passed",
                "mock-triage-v1",
                "v1",
                12,
                Instant.now()
        );
    }

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, CorrelationIdFilter.class, ApprovalController.class})
    static class TestSecurityConfig {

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
        ApprovalFacade approvalFacade() {
            return mock(ApprovalFacade.class);
        }
    }
}
