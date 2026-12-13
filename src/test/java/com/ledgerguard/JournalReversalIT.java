package com.ledgerguard;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalEntryResponse;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.ledger.ReversalRequestStatus;
import com.ledgerguard.ledger.ReversalRequestView;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.MatchStatus;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.reconciliation.SettlementBatchItemInput;
import com.ledgerguard.shared.BusinessRuleViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class JournalReversalIT {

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

    @Test
    void enforcesAuthenticatedTwoStepReversalFlowAuditsBothActorsAndRejectsUnauthorizedCalls() throws Exception {
        String ingestionBearer = TestJwtFactory.bearer("svc.ingestion", "INGESTION");
        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String checkerBobBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");
        String adminAliceBearer = TestJwtFactory.bearer("ops.alice", "ADMIN");
        String auditorBearer = TestJwtFactory.bearer("sec.auditor", "AUDITOR");

        AccountView gatewayAsset = ledgerFacade.createAccount(
                "REV-GW-" + UUID.randomUUID().toString().substring(0, 8),
                "Gateway Receivable",
                AccountType.ASSET,
                "INR"
        );
        AccountView merchantLiability = ledgerFacade.createAccount(
                "REV-MERCH-" + UUID.randomUUID().toString().substring(0, 8),
                "Merchant Payable",
                AccountType.LIABILITY,
                "INR"
        );

        PostedJournalResult original = ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-REV-100",
                "Original customer payment",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(gatewayAsset.id(), PostingDirection.DEBIT, 50_000L),
                        new PostingCommand(merchantLiability.id(), PostingDirection.CREDIT, 50_000L)
                )
        ));
        assertThat(ledgerFacade.getAccount(gatewayAsset.id()).balancePaise()).isEqualTo(50_000L);
        assertThat(ledgerFacade.getAccount(merchantLiability.id()).balancePaise()).isEqualTo(50_000L);

        // Unauthorized roles (INGESTION) -> 403 Forbidden
        mockMvc.perform(post("/api/v1/journals/{journalId}/reversal-requests", original.journalEntryId())
                        .header("Authorization", ingestionBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Unauthorized ingestion attempt" }
                                """))
                .andExpect(status().isForbidden());

        // Legacy direct single-call /reverse is blocked with 422 even for OPS_CHECKER
        mockMvc.perform(post("/api/v1/journals/{journalId}/reverse", original.journalEntryId())
                        .header("Authorization", checkerBobBearer)
                        .header("Idempotency-Key", "rev-direct-422-" + UUID.randomUUID())
                        .header("X-Second-Approver", "senior.priya")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Direct single-call attempt", "approvedBy": "senior.priya" }
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        // Step 1a: Create initial PENDING request -> Checker rejects -> DB records REJECTED & audit event, and frees journal slot
        MvcResult firstReqRes = mockMvc.perform(post("/api/v1/journals/{journalId}/reversal-requests", original.journalEntryId())
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Erroneous initial reversal request" }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        ReversalRequestView rejectedReq = objectMapper.readValue(
                firstReqRes.getResponse().getContentAsString(),
                ReversalRequestView.class
        );

        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/reject", rejectedReq.id())
                        .header("Authorization", checkerBobBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Wrong ticket attached" }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.approvedBy").value("lead.bob"));

        Integer rejectedAuditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_chain_events WHERE aggregate_id = ? AND event_type = 'JOURNAL_REVERSAL_REJECTED' AND actor_id = 'lead.bob'",
                Integer.class,
                rejectedReq.id()
        );
        assertThat(rejectedAuditCount).isEqualTo(1);

        // Step 1b: Partial unique index allows submitting a fresh PENDING request once previous was REJECTED
        MvcResult requestRes = mockMvc.perform(post("/api/v1/journals/{journalId}/reversal-requests", original.journalEntryId())
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Customer refund before settlement" }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.requestedBy").value("ops.alice"))
                .andReturn();

        ReversalRequestView reversalRequest = objectMapper.readValue(
                requestRes.getResponse().getContentAsString(),
                ReversalRequestView.class
        );
        assertThat(reversalRequest.status()).isEqualTo(ReversalRequestStatus.PENDING);

        // Duplicate PENDING reversal request for same journal -> 409 Conflict (partial unique index)
        mockMvc.perform(post("/api/v1/journals/{journalId}/reversal-requests", original.journalEntryId())
                        .header("Authorization", checkerBobBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Duplicate pending request" }
                                """))
                .andExpect(status().isConflict());

        // Requester cannot self-approve even if holding ADMIN role -> 422
        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", reversalRequest.id())
                        .header("Authorization", adminAliceBearer)
                        .header("Idempotency-Key", "rev-self-422-" + UUID.randomUUID()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        // OPS_MAKER cannot approve -> 403 Forbidden
        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", reversalRequest.id())
                        .header("Authorization", makerBearer)
                        .header("Idempotency-Key", "rev-maker-403-" + UUID.randomUUID()))
                .andExpect(status().isForbidden());

        // Step 2: Distinct OPS_CHECKER (lead.bob) approves -> 201 Created, balances return to 0
        String approvalKey = "rev-approve-" + UUID.randomUUID();
        MvcResult reversalResult = mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", reversalRequest.id())
                        .header("Authorization", checkerBobBearer)
                        .header("Idempotency-Key", approvalKey))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entryType").value("REVERSAL"))
                .andExpect(jsonPath("$.reversedJournalId").value(original.journalEntryId().toString()))
                .andExpect(jsonPath("$.reversalReason").value("Customer refund before settlement"))
                .andReturn();

        JournalEntryResponse reversal = objectMapper.readValue(
                reversalResult.getResponse().getContentAsString(),
                JournalEntryResponse.class
        );
        assertThat(ledgerFacade.getAccount(gatewayAsset.id()).balancePaise()).isZero();
        assertThat(ledgerFacade.getAccount(merchantLiability.id()).balancePaise()).isZero();

        var storedReq = jdbcTemplate.queryForMap(
                "SELECT requested_by, approved_by, status FROM journal_reversal_requests WHERE id = ?",
                reversalRequest.id()
        );
        assertThat(storedReq.get("status")).isEqualTo("APPROVED");
        assertThat(storedReq.get("requested_by")).isEqualTo("ops.alice");
        assertThat(storedReq.get("approved_by")).isEqualTo("lead.bob");

        var storedReversalCols = jdbcTemplate.queryForMap(
                "SELECT reversed_by, reversal_approved_by FROM journal_entries WHERE id = ?",
                reversal.journalEntryId()
        );
        assertThat(storedReversalCols.get("reversed_by")).isEqualTo("ops.alice");
        assertThat(storedReversalCols.get("reversal_approved_by")).isEqualTo("lead.bob");

        // Outbox & Audit Chain verification (records both requester & approver events cleanly)
        Integer outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'JournalEntryReversed'",
                Integer.class,
                reversal.journalEntryId()
        );
        assertThat(outboxCount).isEqualTo(1);

        Integer requestedAuditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_chain_events WHERE aggregate_id = ? AND event_type = 'JOURNAL_REVERSAL_REQUESTED' AND actor_id = 'ops.alice'",
                Integer.class,
                reversalRequest.id()
        );
        assertThat(requestedAuditCount).isEqualTo(1);

        Integer reversedAuditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_chain_events WHERE aggregate_id = ? AND event_type = 'JOURNAL_ENTRY_REVERSED' AND actor_id = 'lead.bob'",
                Integer.class,
                reversal.journalEntryId()
        );
        assertThat(reversedAuditCount).isEqualTo(1);

        mockMvc.perform(get("/api/v1/audit/verify-integrity")
                        .header("Authorization", auditorBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true));

        // Idempotent replay with same Idempotency-Key -> 201 with identical body
        MvcResult replayResult = mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", reversalRequest.id())
                        .header("Authorization", checkerBobBearer)
                        .header("Idempotency-Key", approvalKey))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(objectMapper.readValue(replayResult.getResponse().getContentAsString(), JournalEntryResponse.class))
                .isEqualTo(reversal);

        // Requesting another reversal of already-reversed journal -> 409 Conflict
        mockMvc.perform(post("/api/v1/journals/{journalId}/reversal-requests", original.journalEntryId())
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Duplicate reversal attempt" }
                                """))
                .andExpect(status().isConflict());

        // Direct LedgerFacade.reverseJournal remains disabled -> 422
        assertThatThrownBy(() -> ledgerFacade.reverseJournal(original.journalEntryId(), "Bypass", "key-bypass"))
                .isInstanceOf(BusinessRuleViolationException.class);
    }

    @Test
    void rejectsReversalWhenAssetAccountLacksFunds() throws Exception {
        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String checkerBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");

        AccountView cashAsset = ledgerFacade.createAccount(
                "REV-CASH-" + UUID.randomUUID().toString().substring(0, 8),
                "Cash Pool",
                AccountType.ASSET,
                "INR"
        );
        AccountView payoutSink = ledgerFacade.createAccount(
                "REV-SINK-" + UUID.randomUUID().toString().substring(0, 8),
                "Settlement Out",
                AccountType.EXPENSE,
                "INR"
        );
        AccountView customerLiability = ledgerFacade.createAccount(
                "REV-CUST-" + UUID.randomUUID().toString().substring(0, 8),
                "Customer Balance",
                AccountType.LIABILITY,
                "INR"
        );

        PostedJournalResult deposit = ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-DEP-" + UUID.randomUUID(),
                "Deposit 500",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(cashAsset.id(), PostingDirection.DEBIT, 50_000L),
                        new PostingCommand(customerLiability.id(), PostingDirection.CREDIT, 50_000L)
                )
        ));

        ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-OUT-" + UUID.randomUUID(),
                "Spend 400",
                EntryType.FEE,
                "svc.ingestion",
                List.of(
                        new PostingCommand(payoutSink.id(), PostingDirection.DEBIT, 40_000L),
                        new PostingCommand(cashAsset.id(), PostingDirection.CREDIT, 40_000L)
                )
        ));
        assertThat(ledgerFacade.getAccount(cashAsset.id()).balancePaise()).isEqualTo(10_000L);

        MvcResult reqRes = mockMvc.perform(post("/api/v1/journals/{journalId}/reversal-requests", deposit.journalEntryId())
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Insufficient funds reversal test" }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        ReversalRequestView reversalRequest = objectMapper.readValue(
                reqRes.getResponse().getContentAsString(),
                ReversalRequestView.class
        );

        // Approving deposit reversal (50_000) would drive cashAsset to -40_000 -> 422 Unprocessable Entity
        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", reversalRequest.id())
                        .header("Authorization", checkerBearer)
                        .header("Idempotency-Key", "rev-nsf-" + UUID.randomUUID()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        assertThat(ledgerFacade.getAccount(cashAsset.id()).balancePaise()).isEqualTo(10_000L);
    }

    @Test
    void enforcesSeniorCheckerThresholdAbove5000RupeesAndReopensMatchedSettlementOnReversal() throws Exception {
        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String checkerBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");
        String seniorBearer = TestJwtFactory.bearer("senior.priya", "SENIOR_CHECKER");

        AccountView clearingAsset = ledgerFacade.createAccount(
                "REV-HV-CLR-" + UUID.randomUUID().toString().substring(0, 8),
                "HV Clearing",
                AccountType.ASSET,
                "INR"
        );
        AccountView merchantPayable = ledgerFacade.createAccount(
                "REV-HV-MER-" + UUID.randomUUID().toString().substring(0, 8),
                "HV Merchant Payable",
                AccountType.LIABILITY,
                "INR"
        );

        String payRef = "PAY-HV-" + UUID.randomUUID().toString().substring(0, 8);
        PostedJournalResult highPayment = ledgerFacade.postJournalEntry(new PostJournalCommand(
                payRef,
                "High value matched payment",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(clearingAsset.id(), PostingDirection.DEBIT, 600_000L),
                        new PostingCommand(merchantPayable.id(), PostingDirection.CREDIT, 600_000L)
                )
        ));

        // Match this high-value payment in a settlement batch first
        var batch = reconciliationFacade.processJsonBatch(
                "BATCH-HV-REOPEN-" + UUID.randomUUID().toString().substring(0, 6),
                "RAZORPAY",
                null,
                List.of(new SettlementBatchItemInput(
                        payRef,
                        600_000L,
                        0L,
                        "INR",
                        highPayment.createdAt(),
                        "EXACT MATCH FOR " + payRef
                )),
                "ops.alice"
        );
        assertThat(batch.matchedExactCount()).isEqualTo(1);
        UUID itemId = batch.items().get(0).id();

        MvcResult reqRes = mockMvc.perform(post("/api/v1/journals/{journalId}/reversal-requests", highPayment.journalEntryId())
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Chargeback after settlement match" }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        ReversalRequestView reversalReq = objectMapper.readValue(
                reqRes.getResponse().getContentAsString(),
                ReversalRequestView.class
        );

        // Plain OPS_CHECKER cannot approve > 500,000 paise -> 403 Forbidden
        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", reversalReq.id())
                        .header("Authorization", checkerBearer)
                        .header("Idempotency-Key", "rev-hv-chk-403-" + UUID.randomUUID()))
                .andExpect(status().isForbidden());

        // SENIOR_CHECKER approves -> 201 Created, matched settlement reopens to BREAK + OPEN break row
        mockMvc.perform(post("/api/v1/reversal-requests/{requestId}/approve", reversalReq.id())
                        .header("Authorization", seniorBearer)
                        .header("Idempotency-Key", "rev-hv-sen-201-" + UUID.randomUUID()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entryType").value("REVERSAL"));

        String itemStatus = jdbcTemplate.queryForObject(
                "SELECT match_status FROM settlement_items WHERE id = ?",
                String.class,
                itemId
        );
        assertThat(itemStatus).isEqualTo(MatchStatus.BREAK.name());

        var reopenedBreak = jdbcTemplate.queryForMap(
                "SELECT break_reason, status FROM reconciliation_breaks WHERE settlement_item_id = ?",
                itemId
        );
        assertThat(reopenedBreak.get("break_reason")).isEqualTo(BreakReason.MISSING_INTERNAL_ENTRY.name());
        assertThat(reopenedBreak.get("status")).isEqualTo(BreakStatus.OPEN.name());
    }
}
