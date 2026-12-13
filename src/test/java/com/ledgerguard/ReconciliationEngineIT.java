package com.ledgerguard;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.MatchStatus;
import com.ledgerguard.reconciliation.ReconciliationBatchSummary;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.reconciliation.SettlementBatchItemInput;
import com.ledgerguard.reconciliation.SettlementItemView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class ReconciliationEngineIT {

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
    void reconciles5RowCsvAcross3PassesClassifiesBreaksAndRejectsDuplicateFile() throws Exception {
        AccountView gatewayAsset = ledgerFacade.createAccount(
                "RECON-GW-" + UUID.randomUUID().toString().substring(0, 8),
                "Gateway Receivable",
                AccountType.ASSET,
                "INR"
        );
        AccountView merchantLiability = ledgerFacade.createAccount(
                "RECON-MERCH-" + UUID.randomUUID().toString().substring(0, 8),
                "Merchant Payable",
                AccountType.LIABILITY,
                "INR"
        );

        PostedJournalResult pay1001 = postPayment("PAY-1001", 50_000L, gatewayAsset.id(), merchantLiability.id());
        PostedJournalResult pay1002 = postPayment("PAY-1002", 100_000L, gatewayAsset.id(), merchantLiability.id());
        PostedJournalResult pay1003 = postPayment("PAY-1003", 75_000L, gatewayAsset.id(), merchantLiability.id());
        PostedJournalResult pay1004 = postPayment("PAY-1004", 200_000L, gatewayAsset.id(), merchantLiability.id());

        Instant baseTime = pay1001.createdAt();
        String csvContent = String.join("\n",
                "external_reference,settled_amount_paise,reported_fee_paise,currency,settled_at,raw_narration",
                "PAY-1001,50000,0,INR," + baseTime.plus(1, ChronoUnit.HOURS) + ",\"UPI/SETTLE/PAY-1001\"",
                "PAY-1002,98230,1770,INR," + baseTime.plus(2, ChronoUnit.HOURS) + ",\"PG/SETTLE/PAY-1002/MDR+GST\"",
                "UTR-99887766,75000,0,INR," + baseTime.plus(26, ChronoUnit.HOURS) + ",\"UPI/SETTLE/PAY-1003/HDFC\"",
                "PAY-1004,150000,0,INR," + baseTime.plus(3, ChronoUnit.HOURS) + ",\"PG/SHORT/PAY-1004\"",
                "PAY-GHOST-999,30000,0,INR," + baseTime.plus(4, ChronoUnit.HOURS) + ",\"UNKNOWN/SETTLE/PAY-GHOST-999\""
        );

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "hdfc-settlement-2026-12-01.csv",
                "text/csv",
                csvContent.getBytes(StandardCharsets.UTF_8)
        );

        String makerBearer = TestJwtFactory.bearer("ops.maker", "OPS_MAKER");
        MvcResult uploadResult = mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(file)
                        .header("Authorization", makerBearer)
                        .param("batchReference", "BATCH-HDFC-001")
                        .param("sourceProvider", "HDFC_NODAL"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.totalRows").value(5))
                .andExpect(jsonPath("$.matchedExactCount").value(1))
                .andExpect(jsonPath("$.matchedFeeAdjustedCount").value(1))
                .andExpect(jsonPath("$.matchedFuzzyCount").value(1))
                .andExpect(jsonPath("$.breakCount").value(2))
                .andReturn();

        ReconciliationBatchSummary summary = objectMapper.readValue(
                uploadResult.getResponse().getContentAsString(),
                ReconciliationBatchSummary.class
        );

        List<SettlementItemView> items = summary.items();
        assertThat(items).hasSize(5);

        // Row 1: Pass 1 Exact
        assertThat(items.get(0).matchStatus()).isEqualTo(MatchStatus.MATCHED_EXACT);
        assertThat(items.get(0).matchedJournalEntryId()).isEqualTo(pay1001.journalEntryId());
        assertThat(items.get(0).matchConfidence()).isEqualByComparingTo(new BigDecimal("1.0000"));

        // Row 2: Pass 2 MDR+GST Fee Tolerance
        assertThat(items.get(1).matchStatus()).isEqualTo(MatchStatus.MATCHED_FEE_ADJUSTED);
        assertThat(items.get(1).matchedJournalEntryId()).isEqualTo(pay1002.journalEntryId());
        assertThat(items.get(1).matchConfidence()).isEqualByComparingTo(new BigDecimal("0.9500"));

        // Row 3: Pass 3 Fuzzy Narration + T+1 Drift
        assertThat(items.get(2).matchStatus()).isEqualTo(MatchStatus.MATCHED_FUZZY_WINDOW);
        assertThat(items.get(2).matchedJournalEntryId()).isEqualTo(pay1003.journalEntryId());
        assertThat(items.get(2).matchConfidence()).isEqualByComparingTo(new BigDecimal("0.8500"));

        // Row 4 & Row 5: Breaks
        assertThat(items.get(3).matchStatus()).isEqualTo(MatchStatus.BREAK);
        assertThat(items.get(4).matchStatus()).isEqualTo(MatchStatus.BREAK);

        // Verify GET /batches/{batchId}
        mockMvc.perform(get("/api/v1/reconciliation/batches/{batchId}", summary.id())
                        .header("Authorization", makerBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchReference").value("BATCH-HDFC-001"))
                .andExpect(jsonPath("$.items.length()").value(5));

        // Verify GET /breaks?status=OPEN
        MvcResult breaksResult = mockMvc.perform(get("/api/v1/reconciliation/breaks")
                        .header("Authorization", makerBearer)
                        .param("status", "OPEN"))
                .andExpect(status().isOk())
                .andReturn();

        List<ReconciliationBreakView> openBreaks = objectMapper.<List<ReconciliationBreakView>>convertValue(
                        objectMapper.readTree(breaksResult.getResponse().getContentAsString()).get("content"),
                        objectMapper.getTypeFactory().constructCollectionType(List.class, ReconciliationBreakView.class)
                ).stream()
                .filter(b -> summary.id().equals(b.batchId()))
                .toList();
        assertThat(openBreaks).hasSize(2);

        ReconciliationBreakView shortSettlementBreak = openBreaks.stream()
                .filter(b -> "PAY-1004".equals(b.externalReference()))
                .findFirst()
                .orElseThrow();
        assertThat(shortSettlementBreak.breakReason()).isEqualTo(BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE);
        assertThat(shortSettlementBreak.variancePaise()).isEqualTo(-50_000L);
        assertThat(shortSettlementBreak.candidateJournalEntryId()).isEqualTo(pay1004.journalEntryId());
        assertThat(shortSettlementBreak.status()).isEqualTo(BreakStatus.OPEN);

        ReconciliationBreakView missingEntryBreak = openBreaks.stream()
                .filter(b -> "PAY-GHOST-999".equals(b.externalReference()))
                .findFirst()
                .orElseThrow();
        assertThat(missingEntryBreak.breakReason()).isEqualTo(BreakReason.MISSING_INTERNAL_ENTRY);
        assertThat(missingEntryBreak.variancePaise()).isEqualTo(30_000L);
        assertThat(missingEntryBreak.candidateJournalEntryId()).isNull();
        assertThat(missingEntryBreak.status()).isEqualTo(BreakStatus.OPEN);

        // Verify outbox event enqueued in same transaction
        Integer outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'ReconciliationBatchCompleted'",
                Integer.class,
                summary.id()
        );
        assertThat(outboxCount).isEqualTo(1);

        // Re-uploading the exact same CSV file must return 409 Conflict (file_sha256 duplicate protection)
        MockMultipartFile duplicateFile = new MockMultipartFile(
                "file",
                "hdfc-settlement-duplicate.csv",
                "text/csv",
                csvContent.getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(duplicateFile)
                        .header("Authorization", makerBearer)
                        .param("batchReference", "BATCH-HDFC-002")
                        .param("sourceProvider", "HDFC_NODAL"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        // JSON settlement feed endpoint: test DUPLICATE_SETTLEMENT and TIMESTAMP_OUT_OF_WINDOW
        PostedJournalResult pay1005 = postPayment("PAY-1005", 60_000L, gatewayAsset.id(), merchantLiability.id());
        String jsonBatch = """
                {
                  "batchReference": "BATCH-RZP-JSON-001",
                  "sourceProvider": "RAZORPAY_SETTLEMENT",
                  "items": [
                    {
                      "externalReference": "PAY-1001",
                      "settledAmountPaise": 50000,
                      "reportedFeePaise": 0,
                      "currency": "INR",
                      "settledAt": "%s",
                      "rawNarration": "DUP/PAY-1001"
                    },
                    {
                      "externalReference": "UTR-LATE-1005",
                      "settledAmountPaise": 60000,
                      "reportedFeePaise": 0,
                      "currency": "INR",
                      "settledAt": "%s",
                      "rawNarration": "NEFT/RAZORPAY/PAY-1005/LATE"
                    }
                  ]
                }
                """.formatted(
                baseTime.plus(5, ChronoUnit.HOURS),
                pay1005.createdAt().plus(60, ChronoUnit.HOURS)
        );

        MvcResult jsonResult = mockMvc.perform(post("/api/v1/reconciliation/batches")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBatch))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.breakCount").value(2))
                .andReturn();

        ReconciliationBatchSummary jsonSummary = objectMapper.readValue(
                jsonResult.getResponse().getContentAsString(),
                ReconciliationBatchSummary.class
        );
        assertThat(jsonSummary.breaks())
                .extracting(ReconciliationBreakView::breakReason)
                .containsExactly(BreakReason.DUPLICATE_SETTLEMENT, BreakReason.TIMESTAMP_OUT_OF_WINDOW);
    }

    @Test
    void blocksAdjustmentDuplicateAcrossProviderAliasesWhilePermittingUnrelatedProvider() throws Exception {
        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String checkerBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");

        ledgerFacade.createAccount("DEMO_SETTLEMENT_CLEARING", "Settlement Clearing", AccountType.ASSET, "INR");
        ledgerFacade.createAccount("SUSPENSE-CLEARING", "Suspense Clearing", AccountType.LIABILITY, "INR");

        String sharedRef = "ADJ-ALIAS-" + UUID.randomUUID().toString().substring(0, 8);
        String batch1Body = """
                {
                  "batchReference": "BATCH-AL-1-%s",
                  "sourceProvider": "RAZORPAY",
                  "items": [
                    {
                      "externalReference": "%s",
                      "settledAmountPaise": 15000,
                      "reportedFeePaise": 0,
                      "currency": "INR",
                      "settledAt": "%s",
                      "rawNarration": "NEFT INWARD UNMATCHED %s"
                    }
                  ]
                }
                """.formatted(UUID.randomUUID().toString().substring(0, 6), sharedRef, Instant.now(), sharedRef);

        MvcResult b1Res = mockMvc.perform(post("/api/v1/reconciliation/batches")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(batch1Body))
                .andExpect(status().isCreated())
                .andReturn();
        UUID originalBreakId = objectMapper.readValue(
                b1Res.getResponse().getContentAsString(), ReconciliationBatchSummary.class).breaks().get(0).id();

        // Triage + Approve under RAZORPAY -> resolves break via ADJUSTMENT (item remains BREAK, not MATCHED_*)
        String propBody = mockMvc.perform(post("/api/v1/triage/breaks/{id}", originalBreakId)
                        .header("Authorization", makerBearer))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String proposalId = objectMapper.readTree(propBody).get("id").asText();

        String appBody = mockMvc.perform(post("/api/v1/approvals")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "proposalId": "%s",
                                  "makerUserId": "ops.alice",
                                  "makerComment": "Approve under RAZORPAY"
                                }
                                """.formatted(proposalId)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String approvalId = objectMapper.readTree(appBody).get("id").asText();

        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header("Authorization", checkerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "checkerUserId": "lead.bob",
                                  "decision": "APPROVE",
                                  "checkerComment": "Approved"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED_AND_POSTED"));

        // Resubmit SAME reference under alias RAZORPAY_SETTLEMENT -> must be DUPLICATE_SETTLEMENT and blocked
        String aliasBody = """
                {
                  "batchReference": "BATCH-AL-2-%s",
                  "sourceProvider": "RAZORPAY_SETTLEMENT",
                  "items": [
                    {
                      "externalReference": "%s",
                      "settledAmountPaise": 15000,
                      "reportedFeePaise": 0,
                      "currency": "INR",
                      "settledAt": "%s",
                      "rawNarration": "ALIAS RESUBMIT %s"
                    }
                  ]
                }
                """.formatted(UUID.randomUUID().toString().substring(0, 6), sharedRef, Instant.now(), sharedRef);

        MvcResult aliasRes = mockMvc.perform(post("/api/v1/reconciliation/batches")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(aliasBody))
                .andExpect(status().isCreated())
                .andReturn();
        ReconciliationBreakView aliasBreak = objectMapper.readValue(
                aliasRes.getResponse().getContentAsString(), ReconciliationBatchSummary.class).breaks().get(0);
        assertThat(aliasBreak.breakReason()).isEqualTo(BreakReason.DUPLICATE_SETTLEMENT);

        // Unrelated provider STRIPE with same adjustment-resolved reference stays MISSING_INTERNAL_ENTRY & unblocked
        String stripeBody = """
                {
                  "batchReference": "BATCH-AL-3-%s",
                  "sourceProvider": "STRIPE",
                  "items": [
                    {
                      "externalReference": "%s",
                      "settledAmountPaise": 15000,
                      "reportedFeePaise": 0,
                      "currency": "INR",
                      "settledAt": "%s",
                      "rawNarration": "STRIPE INDEPENDENT %s"
                    }
                  ]
                }
                """.formatted(UUID.randomUUID().toString().substring(0, 6), sharedRef, Instant.now(), sharedRef);

        MvcResult stripeRes = mockMvc.perform(post("/api/v1/reconciliation/batches")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stripeBody))
                .andExpect(status().isCreated())
                .andReturn();
        ReconciliationBreakView stripeBreak = objectMapper.readValue(
                stripeRes.getResponse().getContentAsString(), ReconciliationBatchSummary.class).breaks().get(0);
        assertThat(stripeBreak.breakReason()).isEqualTo(BreakReason.MISSING_INTERNAL_ENTRY);

        String sProp = mockMvc.perform(post("/api/v1/triage/breaks/{id}", stripeBreak.id())
                        .header("Authorization", makerBearer))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String sPropId = objectMapper.readTree(sProp).get("id").asText();

        mockMvc.perform(post("/api/v1/approvals")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "proposalId": "%s",
                                  "makerUserId": "ops.alice",
                                  "makerComment": "Unrelated provider adjustment"
                                }
                                """.formatted(sPropId)))
                .andExpect(status().isCreated());
    }

    @Test
    void atomicBatchCounterUpdateUnderConcurrentReversalsAndStrictMatchedJournalLookup() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        AccountView clearing = ledgerFacade.createAccount(
                "CONC-CLR-" + suffix, "Clearing", AccountType.ASSET, "INR");
        AccountView payable = ledgerFacade.createAccount(
                "CONC-PAY-" + suffix, "Payable", AccountType.LIABILITY, "INR");

        String sharedRef = "SHARED-CONC-" + suffix;
        var pay1 = postPayment("CONC-P1-" + suffix, 20_000L, clearing.id(), payable.id());
        var pay2 = postPayment("CONC-P2-" + suffix, 30_000L, clearing.id(), payable.id());
        var paySharedOther = postPayment(sharedRef, 40_000L, clearing.id(), payable.id());

        ReconciliationBatchSummary sharedBatch = reconciliationFacade.processJsonBatch(
                "BATCH-CONC-" + suffix,
                "RAZORPAY_SETTLEMENT",
                null,
                List.of(
                        new SettlementBatchItemInput(
                                "CONC-P1-" + suffix, 20_000L, 0L, "INR",
                                pay1.createdAt().plus(1, ChronoUnit.HOURS), "MATCH 1"),
                        new SettlementBatchItemInput(
                                "CONC-P2-" + suffix, 30_000L, 0L, "INR",
                                pay2.createdAt().plus(1, ChronoUnit.HOURS), "MATCH 2")
                ),
                "ops.alice"
        );
        assertThat(sharedBatch.matchedExactCount()).isEqualTo(2);
        assertThat(sharedBatch.breakCount()).isZero();

        // Separate batch/item sharing externalReference string with another provider journal
        ReconciliationBatchSummary otherBatch = reconciliationFacade.processJsonBatch(
                "BATCH-OTHER-REF-" + suffix,
                "STRIPE",
                null,
                List.of(new SettlementBatchItemInput(
                        sharedRef, 40_000L, 0L, "INR",
                        paySharedOther.createdAt().plus(1, ChronoUnit.HOURS), "MATCH OTHER")),
                "ops.alice"
        );
        assertThat(otherBatch.matchedExactCount()).isEqualTo(1);

        // Reversing pay1 (even with referenceId passed) must NOT disturb paySharedOther matched item
        int untouched = reconciliationFacade.reopenSettlementForReversedJournal(
                UUID.randomUUID(), sharedRef, "Same ref string different journal");
        assertThat(untouched).isZero();
        assertThat(reconciliationFacade.getBatch(otherBatch.id()).matchedExactCount()).isEqualTo(1);

        // Concurrent reversals of pay1 & pay2 in same batch must preserve exact decrements & break increments
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> f1 = executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return reconciliationFacade.reopenSettlementForReversedJournal(
                        pay1.journalEntryId(), "CONC-P1-" + suffix, "Concurrent rev 1");
            });
            Future<Integer> f2 = executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return reconciliationFacade.reopenSettlementForReversedJournal(
                        pay2.journalEntryId(), "CONC-P2-" + suffix, "Concurrent rev 2");
            });
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertThat(f1.get(15, TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(f2.get(15, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }

        ReconciliationBatchSummary after = reconciliationFacade.getBatch(sharedBatch.id());
        assertThat(after.matchedExactCount()).isZero();
        assertThat(after.breakCount()).isEqualTo(2);
    }

    private PostedJournalResult postPayment(
            String referenceId,
            long amountPaise,
            UUID debitAccountId,
            UUID creditAccountId) {
        return ledgerFacade.postJournalEntry(new PostJournalCommand(
                referenceId,
                "Payment " + referenceId,
                EntryType.PAYMENT,
                "test-suite",
                List.of(
                        new PostingCommand(debitAccountId, PostingDirection.DEBIT, amountPaise),
                        new PostingCommand(creditAccountId, PostingDirection.CREDIT, amountPaise)
                )
        ));
    }
}
