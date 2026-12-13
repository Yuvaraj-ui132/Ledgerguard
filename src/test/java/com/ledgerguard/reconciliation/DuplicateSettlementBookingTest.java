package com.ledgerguard.reconciliation;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DuplicateSettlementBookingTest {

    private SettlementBatchRepository batchRepository;
    private SettlementItemRepository itemRepository;
    private ReconciliationBreakRepository breakRepository;
    private LedgerFacade ledgerFacade;
    private OutboxPublisher outboxPublisher;
    private ReconciliationEngineService engine;

    @BeforeEach
    void setUp() {
        batchRepository = mock(SettlementBatchRepository.class);
        itemRepository = mock(SettlementItemRepository.class);
        breakRepository = mock(ReconciliationBreakRepository.class);
        ledgerFacade = mock(LedgerFacade.class);
        outboxPublisher = mock(OutboxPublisher.class);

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
        when(ledgerFacade.findEntriesForReconciliation(eq(EntryType.PAYMENT), any(), any())).thenReturn(List.of());

        engine = new ReconciliationEngineService(
                batchRepository,
                itemRepository,
                breakRepository,
                new SettlementCsvParser(),
                ledgerFacade,
                outboxPublisher,
                mock(AuditRecorder.class),
                new AuditHelper(),
                new ObjectMapper(),
                new ReconciliationProperties(),
                null
        );
    }

    @Test
    void flagsResubmittedMissingSettlementAsDuplicateWhenPriorResolvedOrPendingBreakExists() {
        when(breakRepository.findProviderReferenceKeysByBreakStatusIn(anyList()))
                .thenReturn(Set.of("razorpay_settlement|rzp-missing-01"));

        ReconciliationBatchSummary summary = engine.processJsonBatch(
                "BATCH-DUP-CHECK-2",
                "RAZORPAY_SETTLEMENT",
                null,
                List.of(new SettlementBatchItemInput(
                        "RZP-MISSING-01",
                        25_000L,
                        0L,
                        "INR",
                        Instant.now(),
                        "SECRET_RAW_NARRATION_PAN_ABCDE1234F"
                )),
                "ops.alice"
        );

        assertThat(summary.breakCount()).isEqualTo(1);
        assertThat(summary.breaks().get(0).breakReason()).isEqualTo(BreakReason.DUPLICATE_SETTLEMENT);

        ArgumentCaptor<Object> outboxCaptor = ArgumentCaptor.forClass(Object.class);
        verify(outboxPublisher).enqueue(
                eq("RECONCILIATION_BATCH"),
                eq(summary.id()),
                eq("ReconciliationBatchCompleted"),
                outboxCaptor.capture()
        );
        String outboxJson = new ObjectMapper().writeValueAsString(outboxCaptor.getValue());
        assertThat(outboxJson)
                .contains("BATCH-DUP-CHECK-2")
                .contains("\"totalRows\":1")
                .contains("\"breakCount\":1")
                .doesNotContain("\"items\"")
                .doesNotContain("\"breaks\"")
                .doesNotContain("rawNarration")
                .doesNotContain("SECRET_RAW_NARRATION");
    }

    @Test
    void detectsSiblingOrMatchedSettlementDuplicatesCaseInsensitively() {
        UUID currentBreakId = UUID.randomUUID();
        when(itemRepository.existsMatchedSettlementForProviderReference("RAZORPAY", "pay-1"))
                .thenReturn(false);
        when(breakRepository.existsSiblingBreakForProviderReferenceInStatus(
                eq("RAZORPAY"),
                eq("pay-1"),
                anyList(),
                eq(currentBreakId)))
                .thenReturn(true);

        assertThat(engine.hasSettledOrPendingDuplicate(currentBreakId, "RAZORPAY", "pay-1")).isTrue();
    }
}
