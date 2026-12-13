package com.ledgerguard.reconciliation;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.CorrelationIdFilter;
import com.ledgerguard.shared.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReconciliationHardeningCommit67Test {

    private SettlementBatchRepository batchRepository;
    private SettlementItemRepository itemRepository;
    private ReconciliationBreakRepository breakRepository;
    private LedgerFacade ledgerFacade;
    private OutboxPublisher outboxPublisher;
    private AuditRecorder auditRecorder;
    private ReconciliationEngineService engine;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        batchRepository = mock(SettlementBatchRepository.class);
        itemRepository = mock(SettlementItemRepository.class);
        breakRepository = mock(ReconciliationBreakRepository.class);
        ledgerFacade = mock(LedgerFacade.class);
        outboxPublisher = mock(OutboxPublisher.class);
        auditRecorder = mock(AuditRecorder.class);

        ObjectMapper mapper = new ObjectMapper();

        when(batchRepository.existsByFileSha256(anyString())).thenReturn(false);
        when(batchRepository.existsByBatchReference(anyString())).thenReturn(false);
        when(batchRepository.save(any())).thenAnswer(inv -> {
            SettlementBatchEntity batch = inv.getArgument(0);
            if (batch.getId() == null) {
                ReflectionTestUtils.setField(batch, "id", UUID.randomUUID());
            }
            return batch;
        });
        when(itemRepository.saveAll(anyList())).thenAnswer(inv -> {
            List<SettlementItemEntity> items = inv.getArgument(0);
            for (SettlementItemEntity item : items) {
                if (item.getId() == null) {
                    ReflectionTestUtils.setField(item, "id", UUID.randomUUID());
                }
            }
            return items;
        });
        when(breakRepository.saveAll(anyList())).thenAnswer(inv -> {
            List<ReconciliationBreakEntity> breaks = inv.getArgument(0);
            for (ReconciliationBreakEntity brk : breaks) {
                if (brk.getId() == null) {
                    ReflectionTestUtils.setField(brk, "id", UUID.randomUUID());
                }
            }
            return breaks;
        });
        when(itemRepository.findAllClaimedJournalEntryIds()).thenReturn(Set.of());
        when(itemRepository.findAllPreviouslyMatchedExternalReferences()).thenReturn(Set.of());

        engine = new ReconciliationEngineService(
                batchRepository,
                itemRepository,
                breakRepository,
                new SettlementCsvParser(),
                ledgerFacade,
                outboxPublisher,
                auditRecorder,
                new AuditHelper(),
                mapper,
                new ReconciliationProperties(),
                null
        );

        ReconciliationFacade facadeMock = mock(ReconciliationFacade.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new ReconciliationController(facadeMock, new AuditHelper()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new CorrelationIdFilter())
                .build();
    }

    @Test
    void jsonBatchExceeding1000ItemsIsRejectedByBothServiceAndControllerValidation() throws Exception {
        Instant now = Instant.parse("2026-12-01T10:00:00Z");
        List<SettlementBatchItemInput> oversized = IntStream.range(0, 1_001)
                .mapToObj(i -> new SettlementBatchItemInput(
                        "PAY-" + i, 10_000L, 0L, "INR", now, "UPI/PAY-" + i))
                .toList();

        assertThatThrownBy(() -> engine.processJsonBatch(
                "BATCH-TOO-BIG", "RAZORPAY", null, oversized, "ops.alice"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1000");

        verifyNoInteractions(batchRepository, auditRecorder);

        StringBuilder jsonItems = new StringBuilder("[");
        for (int i = 0; i < 1_001; i++) {
            if (i > 0) {
                jsonItems.append(',');
            }
            jsonItems.append("""
                    {"externalReference":"PAY-%d","settledAmountPaise":10000,"reportedFeePaise":0,"currency":"INR","settledAt":"2026-12-01T10:00:00Z","rawNarration":"UPI/PAY-%d"}
                    """.formatted(i, i));
        }
        jsonItems.append(']');

        String oversizedPayload = """
                {
                  "batchReference": "BATCH-JSON-1001",
                  "sourceProvider": "RAZORPAY",
                  "items": %s
                }
                """.formatted(jsonItems);

        mockMvc.perform(post("/api/v1/reconciliation/batches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversizedPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void jsonBatchRejectsNarrationExceeding2000Characters() throws Exception {
        Instant now = Instant.parse("2026-12-01T10:00:00Z");
        String longNarration = "N".repeat(2_001);

        assertThatThrownBy(() -> engine.processJsonBatch(
                "BATCH-NARR-LIMIT",
                "RAZORPAY",
                null,
                List.of(new SettlementBatchItemInput("PAY-NAR-1", 10_000L, 0L, "INR", now, longNarration)),
                "ops.alice"
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2000");

        verifyNoInteractions(batchRepository, auditRecorder);

        mockMvc.perform(post("/api/v1/reconciliation/batches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "batchReference": "BATCH-JSON-NARR-2001",
                                  "sourceProvider": "RAZORPAY",
                                  "items": [
                                    {
                                      "externalReference": "PAY-NAR-1",
                                      "settledAmountPaise": 10000,
                                      "reportedFeePaise": 0,
                                      "currency": "INR",
                                      "settledAt": "2026-12-01T10:00:00Z",
                                      "rawNarration": "%s"
                                    }
                                  ]
                                }
                                """.formatted(longNarration)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void processingSettlementBatchRecordsReconciliationBatchUploadedAuditEvent() {
        Instant now = Instant.parse("2026-12-01T10:00:00Z");
        when(ledgerFacade.findEntriesForReconciliation(any(), any(), any())).thenReturn(List.of());

        ReconciliationBatchSummary summary = engine.processJsonBatch(
                "BATCH-AUD-RECORD",
                "RAZORPAY",
                "sha-aud-batch-1",
                List.of(new SettlementBatchItemInput("PAY-MISS-1", 10_000L, 0L, "INR", now, "UPI/PAY-MISS-1")),
                "ops.alice"
        );

        verify(auditRecorder).recordEvent(
                eq("RECONCILIATION_BATCH_UPLOADED"),
                eq("RECONCILIATION_BATCH"),
                eq(summary.id()),
                any()
        );
    }

    @Test
    void v12MigrationEnforcesPartialUniqueIndexAgainstConcurrentJournalDoubleClaims() throws Exception {
        String v12Sql = Files.readString(
                Path.of("src/main/resources/db/migration/V12__harden_reconciliation_uniqueness_and_audit.sql"));
        assertThat(v12Sql)
                .contains("CREATE UNIQUE INDEX")
                .contains("settlement_items (matched_journal_entry_id)")
                .contains("WHERE matched_journal_entry_id IS NOT NULL");
    }
}
