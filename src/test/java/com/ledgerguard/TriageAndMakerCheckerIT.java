package com.ledgerguard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.approval.AdjustmentApprovalView;
import com.ledgerguard.approval.ApprovalStatus;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.ReconciliationBatchSummary;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.reconciliation.SettlementBatchItemInput;
import com.ledgerguard.triage.BreakTriageProposalView;
import com.ledgerguard.triage.GuardrailStatus;
import com.ledgerguard.triage.ProposedAction;
import com.ledgerguard.triage.TriageModelClient;
import com.ledgerguard.triage.TriageProposalOutput;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class TriageAndMakerCheckerIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("ledgerguard")
            .withUsername("ledgerguard")
            .withPassword("ledgerguard");

    @DynamicPropertySource
    static void registerDataSourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LedgerFacade ledgerFacade;

    @Autowired
    private ReconciliationFacade reconciliationFacade;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private TriageModelClient triageModelClient;

    @Test
    void enforcesGuardrailsSegregationOfDutiesAndPostsApprovedAdjustment() throws Exception {
        AccountView gatewayClearing = ledgerFacade.createAccount(
                "TRIAGE-GW-" + UUID.randomUUID().toString().substring(0, 8),
                "Gateway Clearing",
                AccountType.ASSET,
                "INR"
        );
        AccountView pgFeesExpense = ledgerFacade.createAccount(
                "TRIAGE-FEE-" + UUID.randomUUID().toString().substring(0, 8),
                "Payment Gateway Fees",
                AccountType.EXPENSE,
                "INR"
        );
        AccountView suspenseLiability = ledgerFacade.createAccount(
                "TRIAGE-SUSP-" + UUID.randomUUID().toString().substring(0, 8),
                "Suspense Liability",
                AccountType.LIABILITY,
                "INR"
        );

        var pay4001 = ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-4001",
                "Customer payment PAY-4001",
                EntryType.PAYMENT,
                "test-suite",
                List.of(
                        new PostingCommand(gatewayClearing.id(), PostingDirection.DEBIT, 200_000L),
                        new PostingCommand(suspenseLiability.id(), PostingDirection.CREDIT, 200_000L)
                )
        ));

        ReconciliationBatchSummary batch = reconciliationFacade.processJsonBatch(
                "BATCH-TRIAGE-4001",
                "RAZORPAY_SETTLEMENT",
                null,
                List.of(new SettlementBatchItemInput(
                        "PAY-4001",
                        150_000L,
                        0L,
                        "INR",
                        pay4001.createdAt().plus(2, ChronoUnit.HOURS),
                        "PG/SHORT/PAY-4001"
                )),
                "test-suite"
        );
        assertThat(batch.breakCount()).isEqualTo(1);
        UUID breakId = batch.breaks().get(0).id();
        assertThat(batch.breaks().get(0).variancePaise()).isEqualTo(-50_000L);
        assertThat(batch.breaks().get(0).status()).isEqualTo(BreakStatus.OPEN);

        when(triageModelClient.modelId()).thenReturn("stub-triage-model");
        when(triageModelClient.promptVersion()).thenReturn("v1.0");

        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String aliceDualRoleBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER", "OPS_CHECKER");
        String checkerBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");

        // 1. Guardrail rejection: model proposes 999_999 paise > 50_000 variance cap
        when(triageModelClient.proposeResolution(any(), any(), any())).thenReturn(new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                pgFeesExpense.id(),
                gatewayClearing.id(),
                999_999L,
                new BigDecimal("0.9100"),
                "Excessive fee proposal that must be blocked",
                List.of("PAY-4001")
        ));

        MvcResult blockedTriageRes = mockMvc.perform(post("/api/v1/triage/breaks/{breakId}", breakId)
                        .header("Authorization", makerBearer))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.guardrailStatus").value("BLOCKED_BY_GUARDRAIL"))
                .andReturn();

        BreakTriageProposalView blockedProposal = objectMapper.readValue(
                blockedTriageRes.getResponse().getContentAsString(),
                BreakTriageProposalView.class
        );

        mockMvc.perform(post("/api/v1/approvals")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "proposalId": "%s",
                                  "makerUserId": "ops.alice",
                                  "makerComment": "Attempting blocked submission"
                                }
                                """.formatted(blockedProposal.id())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        // 2. Valid AI proposal: POST_FEE_ADJUSTMENT 50_000 paise, confidence 0.92
        when(triageModelClient.proposeResolution(any(), any(), any())).thenReturn(new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                pgFeesExpense.id(),
                gatewayClearing.id(),
                50_000L,
                new BigDecimal("0.9200"),
                "Short-settlement matches unrecorded gateway fee of ₹500.00",
                List.of("PAY-4001")
        ));

        MvcResult validTriageRes = mockMvc.perform(post("/api/v1/triage/breaks/{breakId}", breakId)
                        .header("Authorization", makerBearer))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.guardrailStatus").value("PASSED"))
                .andExpect(jsonPath("$.proposedAction").value("POST_FEE_ADJUSTMENT"))
                .andReturn();

        BreakTriageProposalView validProposal = objectMapper.readValue(
                validTriageRes.getResponse().getContentAsString(),
                BreakTriageProposalView.class
        );
        assertThat(reconciliationFacade.findBreakById(breakId).orElseThrow().status())
                .isEqualTo(BreakStatus.AI_TRIAGED);

        // 3. Maker submits proposal -> PENDING_CHECKER, then attempts self-approval -> 422
        MvcResult submitRes = mockMvc.perform(post("/api/v1/approvals")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "proposalId": "%s",
                                  "makerUserId": "ops.alice",
                                  "makerComment": "Verified gateway deduction invoice"
                                }
                                """.formatted(validProposal.id())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING_CHECKER"))
                .andReturn();

        AdjustmentApprovalView submittedApproval = objectMapper.readValue(
                submitRes.getResponse().getContentAsString(),
                AdjustmentApprovalView.class
        );
        assertThat(reconciliationFacade.findBreakById(breakId).orElseThrow().status())
                .isEqualTo(BreakStatus.PENDING_APPROVAL);

        mockMvc.perform(get("/api/v1/approvals")
                        .header("Authorization", makerBearer)
                        .param("status", "PENDING_CHECKER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1));

        mockMvc.perform(post("/api/v1/approvals/{approvalId}/decision", submittedApproval.id())
                        .header("Authorization", aliceDualRoleBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "checkerUserId": "ops.alice",
                                  "decision": "APPROVE",
                                  "checkerComment": "Self-approval attempt"
                                }
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("Maker and Checker must be distinct operators"));

        Integer adjustmentCountBeforeCheck = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal_entries WHERE entry_type = 'ADJUSTMENT'",
                Integer.class
        );
        assertThat(adjustmentCountBeforeCheck).isZero();

        // 4. Distinct Checker lead.bob approves -> APPROVED_AND_POSTED, RESOLVED, balances updated, outbox enqueued
        MvcResult decisionRes = mockMvc.perform(post("/api/v1/approvals/{approvalId}/decision", submittedApproval.id())
                        .header("Authorization", checkerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "checkerUserId": "lead.bob",
                                  "decision": "APPROVE",
                                  "checkerComment": "Approved after fee statement review"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED_AND_POSTED"))
                .andReturn();

        AdjustmentApprovalView approvedView = objectMapper.readValue(
                decisionRes.getResponse().getContentAsString(),
                AdjustmentApprovalView.class
        );
        assertThat(approvedView.postedJournalEntryId()).isNotNull();
        assertThat(reconciliationFacade.findBreakById(breakId).orElseThrow().status())
                .isEqualTo(BreakStatus.RESOLVED);

        assertThat(ledgerFacade.getAccount(pgFeesExpense.id()).balancePaise()).isEqualTo(50_000L);
        assertThat(ledgerFacade.getAccount(gatewayClearing.id()).balancePaise()).isEqualTo(150_000L);

        Integer outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'BreakAdjustmentApproved'",
                Integer.class,
                approvedView.id()
        );
        assertThat(outboxCount).isEqualTo(1);

        // 5. RAG Closed Loop: Checker approval persisted precedent in pgvector resolved_break_memories
        var storedMemory = jdbcTemplate.queryForMap(
                "SELECT provider, approved_action, debit_account_id, credit_account_id, rationale FROM resolved_break_memories WHERE break_id = ?",
                breakId
        );
        assertThat(storedMemory.get("provider")).isEqualTo("RAZORPAY_SETTLEMENT");
        assertThat(storedMemory.get("approved_action")).isEqualTo("POST_FEE_ADJUSTMENT");
        assertThat(storedMemory.get("debit_account_id")).isEqualTo(pgFeesExpense.id());
        assertThat(storedMemory.get("credit_account_id")).isEqualTo(gatewayClearing.id());
        assertThat((String) storedMemory.get("rationale")).contains("Approved after fee statement review");

        // 6. Second similar break from same provider retrieves the first break in evidence_json.historicalPrecedents
        var pay4002 = ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-4002",
                "Customer payment PAY-4002",
                EntryType.PAYMENT,
                "test-suite",
                List.of(
                        new PostingCommand(gatewayClearing.id(), PostingDirection.DEBIT, 200_000L),
                        new PostingCommand(suspenseLiability.id(), PostingDirection.CREDIT, 200_000L)
                )
        ));
        ReconciliationBatchSummary batch2 = reconciliationFacade.processJsonBatch(
                "BATCH-TRIAGE-4002",
                "RAZORPAY_SETTLEMENT",
                null,
                List.of(new SettlementBatchItemInput(
                        "PAY-4002",
                        150_000L,
                        0L,
                        "INR",
                        pay4002.createdAt().plus(2, ChronoUnit.HOURS),
                        "PG/SHORT/PAY-4002"
                )),
                "test-suite"
        );
        UUID breakId2 = batch2.breaks().get(0).id();

        when(triageModelClient.proposeResolution(any(), any(), any())).thenReturn(new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                pgFeesExpense.id(),
                gatewayClearing.id(),
                50_000L,
                new BigDecimal("0.9300"),
                "Matched prior RAZORPAY_SETTLEMENT fee short-settlement precedent",
                List.of("PAY-4002")
        ));

        MvcResult ragTriageRes = mockMvc.perform(post("/api/v1/triage/breaks/{breakId}", breakId2)
                        .header("Authorization", makerBearer))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.guardrailStatus").value("PASSED"))
                .andExpect(jsonPath("$.evidenceJson.historicalPrecedents.length()").value(1))
                .andExpect(jsonPath("$.evidenceJson.historicalPrecedents[0].breakId").value(breakId.toString()))
                .andExpect(jsonPath("$.evidenceJson.historicalPrecedents[0].approvedAction").value("POST_FEE_ADJUSTMENT"))
                .andReturn();

        BreakTriageProposalView ragProposal = objectMapper.readValue(
                ragTriageRes.getResponse().getContentAsString(),
                BreakTriageProposalView.class
        );
        double similarity = ragProposal.evidenceJson().get("historicalPrecedents").get(0).get("similarity").asDouble();
        assertThat(similarity).isGreaterThan(0.70);

        // 7. Precedents never bypass TriagePolicyGuardrailService
        when(triageModelClient.proposeResolution(any(), any(), any())).thenReturn(new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                pgFeesExpense.id(),
                gatewayClearing.id(),
                999_999L,
                new BigDecimal("0.9500"),
                "Excessive proposal despite precedent",
                List.of("PAY-4002")
        ));
        mockMvc.perform(post("/api/v1/triage/breaks/{breakId}", breakId2)
                        .header("Authorization", makerBearer))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.guardrailStatus").value("BLOCKED_BY_GUARDRAIL"))
                .andExpect(jsonPath("$.evidenceJson.historicalPrecedents[0].breakId").value(breakId.toString()));

        // 8. Checker REJECT must NOT store a memory in resolved_break_memories
        MvcResult submitRes2 = mockMvc.perform(post("/api/v1/approvals")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "proposalId": "%s",
                                  "makerUserId": "ops.alice",
                                  "makerComment": "Submitting second fee break"
                                }
                                """.formatted(ragProposal.id())))
                .andExpect(status().isCreated())
                .andReturn();
        AdjustmentApprovalView submittedApproval2 = objectMapper.readValue(
                submitRes2.getResponse().getContentAsString(),
                AdjustmentApprovalView.class
        );
        mockMvc.perform(post("/api/v1/approvals/{approvalId}/decision", submittedApproval2.id())
                        .header("Authorization", checkerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "checkerUserId": "lead.bob",
                                  "decision": "REJECT",
                                  "checkerComment": "Need updated GST invoice first"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        Integer rejectedMemoryCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM resolved_break_memories WHERE break_id = ?",
                Integer.class,
                breakId2
        );
        assertThat(rejectedMemoryCount).isZero();
    }
}
