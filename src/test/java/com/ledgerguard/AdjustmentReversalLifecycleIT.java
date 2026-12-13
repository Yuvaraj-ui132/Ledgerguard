package com.ledgerguard;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.approval.AdjustmentApprovalView;
import com.ledgerguard.approval.ApprovalFacade;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.ledger.ReversalRequestView;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.ReconciliationBatchSummary;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.reconciliation.SettlementBatchItemInput;
import com.ledgerguard.triage.BreakTriageProposalView;
import com.ledgerguard.triage.ProposedAction;
import com.ledgerguard.triage.TriageModelClient;
import com.ledgerguard.triage.TriageProposalOutput;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
class AdjustmentReversalLifecycleIT {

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
    private ApprovalFacade approvalFacade;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private TriageModelClient triageModelClient;

    @Test
    void fullCycleReversalSupersedesApprovalInvalidatesMemoryReopensBreakAndPostsCorrectedAdjustment() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        AccountView clearing = ledgerFacade.createAccount(
                "DEMO_SETTLEMENT_CLEARING", "Clearing", AccountType.ASSET, "INR");
        AccountView feeExpense = ledgerFacade.createAccount(
                "DEMO_GATEWAY_FEE_EXPENSE", "Fee Expense", AccountType.EXPENSE, "INR");
        AccountView merchantPayable = ledgerFacade.createAccount(
                "REV-MER-" + suffix, "Merchant Payable", AccountType.LIABILITY, "INR");

        var payment = ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-REV-LIFECYCLE-" + suffix,
                "Customer payment",
                EntryType.PAYMENT,
                "test-suite",
                List.of(
                        new PostingCommand(clearing.id(), PostingDirection.DEBIT, 100_000L),
                        new PostingCommand(merchantPayable.id(), PostingDirection.CREDIT, 100_000L)
                )
        ));

        ReconciliationBatchSummary batch = reconciliationFacade.processJsonBatch(
                "BATCH-ADJ-REV-" + suffix,
                "RAZORPAY_SETTLEMENT",
                null,
                List.of(new SettlementBatchItemInput(
                        "PAY-REV-LIFECYCLE-" + suffix,
                        80_000L,
                        0L,
                        "INR",
                        payment.createdAt().plus(1, ChronoUnit.HOURS),
                        "PG/SHORT/" + suffix
                )),
                "ops.alice"
        );
        UUID breakId = batch.breaks().get(0).id();

        when(triageModelClient.modelId()).thenReturn("stub-triage-model");
        when(triageModelClient.promptVersion()).thenReturn("v1.0");
        when(triageModelClient.proposeResolution(any(), any(), any())).thenReturn(new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                feeExpense.id(),
                clearing.id(),
                20_000L,
                new BigDecimal("0.9300"),
                "Initial fee adjustment",
                List.of("PAY-REV-LIFECYCLE-" + suffix)
        ));

        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String checkerBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");
        String reviewerBearer = TestJwtFactory.bearer("lead.carol", "OPS_CHECKER");

        BreakTriageProposalView proposal1 = objectMapper.readValue(
                mockMvc.perform(post("/api/v1/triage/breaks/{breakId}", breakId)
                                .header("Authorization", makerBearer))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(),
                BreakTriageProposalView.class
        );

        AdjustmentApprovalView approval1 = objectMapper.readValue(
                mockMvc.perform(post("/api/v1/approvals")
                                .header("Authorization", makerBearer)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"proposalId":"%s","makerUserId":"ops.alice","makerComment":"First pass"}
                                        """.formatted(proposal1.id())))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(),
                AdjustmentApprovalView.class
        );

        AdjustmentApprovalView postedApproval1 = objectMapper.readValue(
                mockMvc.perform(post("/api/v1/approvals/{approvalId}/decision", approval1.id())
                                .header("Authorization", checkerBearer)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"checkerUserId":"lead.bob","decision":"APPROVE","checkerComment":"Approve first"}
                                        """))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("APPROVED_AND_POSTED"))
                        .andReturn().getResponse().getContentAsString(),
                AdjustmentApprovalView.class
        );

        UUID originalAdjJournalId = postedApproval1.postedJournalEntryId();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM resolved_break_memories WHERE break_id = ?",
                Integer.class,
                breakId)).isEqualTo(1);
        assertThat(ledgerFacade.findEntryByReferenceId("ADJ-" + breakId)).isPresent();

        // Reverse the posted adjustment via two-step Maker-Checker reversal flow
        ReversalRequestView revRequest = objectMapper.readValue(
                mockMvc.perform(post("/api/v1/journals/{journalId}/reversal-requests", originalAdjJournalId)
                                .header("Authorization", makerBearer)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Mistaken fee posting needs correction"}
                                        """))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(),
                ReversalRequestView.class
        );

        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", revRequest.id())
                        .header("Authorization", reviewerBearer)
                        .header("Idempotency-Key", "rev-adj-" + suffix))
                .andExpect(status().isCreated());

        // Approval is SUPERSEDED, precedent memory deleted, break is OPEN, separate audit rows present
        String statusInDb = jdbcTemplate.queryForObject(
                "SELECT status FROM adjustment_approvals WHERE id = ?",
                String.class,
                approval1.id());
        assertThat(statusInDb).isEqualTo("SUPERSEDED");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM resolved_break_memories WHERE break_id = ?",
                Integer.class,
                breakId)).isZero();
        assertThat(reconciliationFacade.findBreakById(breakId).orElseThrow().status())
                .isEqualTo(BreakStatus.OPEN);

        Integer supersededAuditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_chain_events WHERE event_type = 'APPROVAL_SUPERSEDED' AND aggregate_id = ?",
                Integer.class,
                approval1.id());
        assertThat(supersededAuditCount).isEqualTo(1);

        Integer reopenedAuditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_chain_events WHERE event_type = 'RECONCILIATION_BREAK_REOPENED' AND aggregate_id = ?",
                Integer.class,
                breakId);
        assertThat(reopenedAuditCount).isEqualTo(1);

        // Fresh AI triage & second approval posts sequential reference ADJ-<breakId>-2
        BreakTriageProposalView proposal2 = objectMapper.readValue(
                mockMvc.perform(post("/api/v1/triage/breaks/{breakId}", breakId)
                                .header("Authorization", makerBearer))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(),
                BreakTriageProposalView.class
        );

        AdjustmentApprovalView approval2 = objectMapper.readValue(
                mockMvc.perform(post("/api/v1/approvals")
                                .header("Authorization", makerBearer)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"proposalId":"%s","makerUserId":"ops.alice","makerComment":"Second corrected pass"}
                                        """.formatted(proposal2.id())))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(),
                AdjustmentApprovalView.class
        );

        mockMvc.perform(post("/api/v1/approvals/{approvalId}/decision", approval2.id())
                        .header("Authorization", checkerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"checkerUserId":"lead.bob","decision":"APPROVE","checkerComment":"Approve second"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED_AND_POSTED"));

        assertThat(ledgerFacade.findEntryByReferenceId("ADJ-" + breakId + "-2")).isPresent();
        assertThat(reconciliationFacade.findBreakById(breakId).orElseThrow().status())
                .isEqualTo(BreakStatus.RESOLVED);
        assertThat(approvalFacade.listApprovals(com.ledgerguard.approval.ApprovalStatus.SUPERSEDED))
                .extracting(AdjustmentApprovalView::id)
                .contains(approval1.id());

        // Attempting a forbidden direct RESOLVED -> OPEN transition stays blocked
        assertThatThrownBy(() -> reconciliationFacade.transitionBreakStatus(
                breakId, BreakStatus.RESOLVED, BreakStatus.OPEN))
                .hasMessageContaining("Invalid break status transition");

        // Verify approvals list filter endpoint works for SUPERSEDED
        mockMvc.perform(get("/api/v1/approvals")
                        .header("Authorization", checkerBearer)
                        .param("status", "SUPERSEDED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(approval1.id().toString()));
    }
}
