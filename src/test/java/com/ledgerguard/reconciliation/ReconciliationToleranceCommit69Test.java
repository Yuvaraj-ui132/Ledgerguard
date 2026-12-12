package com.ledgerguard.reconciliation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReconciliationToleranceCommit69Test {

    @Test
    void tightenedDefaultToleranceRoutesShortfallsAboveTwoPercentPlusTwoInrToBreakReview() {
        ReconciliationProperties defaults = new ReconciliationProperties();
        assertThat(defaults.getFeeToleranceBps()).isEqualTo(200L);
        assertThat(defaults.getFeeBufferPaise()).isEqualTo(200L);

        SettlementBatchRepository batchRepo = mock(SettlementBatchRepository.class);
        SettlementItemRepository itemRepo = mock(SettlementItemRepository.class);
        ReconciliationBreakRepository breakRepo = mock(ReconciliationBreakRepository.class);
        LedgerFacade ledgerFacade = mock(LedgerFacade.class);

        when(batchRepo.existsByFileSha256(anyString())).thenReturn(false);
        when(batchRepo.existsByBatchReference(anyString())).thenReturn(false);
        when(batchRepo.save(any())).thenAnswer(inv -> {
            SettlementBatchEntity b = inv.getArgument(0);
            ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(itemRepo.saveAll(anyList())).thenAnswer(inv -> {
            List<SettlementItemEntity> items = inv.getArgument(0);
            for (SettlementItemEntity item : items) {
                if (item.getId() == null) {
                    ReflectionTestUtils.setField(item, "id", UUID.randomUUID());
                }
            }
            return items;
        });
        when(breakRepo.saveAll(anyList())).thenAnswer(inv -> {
            List<ReconciliationBreakEntity> breaks = inv.getArgument(0);
            breaks.forEach(b -> ReflectionTestUtils.setField(b, "id", UUID.randomUUID()));
            return breaks;
        });
        when(itemRepo.findAllClaimedJournalEntryIds()).thenReturn(Set.of());
        when(itemRepo.findAllPreviouslyMatchedExternalReferences()).thenReturn(Set.of());

        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        ReconciliationEngineService engine = new ReconciliationEngineService(
                batchRepo, itemRepo, breakRepo, new SettlementCsvParser(), ledgerFacade,
                mock(OutboxPublisher.class), mock(AuditRecorder.class), new AuditHelper(),
                mapper, defaults, null
        );

        Instant baseTime = Instant.parse("2026-12-01T10:00:00Z");
        JournalEntryView withinCapJournal = new JournalEntryView(
                UUID.randomUUID(), "PAY-TOL-OK", "Within 2%+200p", EntryType.PAYMENT,
                100_000L, baseTime, List.of(), "INR");
        JournalEntryView beyondCapJournal = new JournalEntryView(
                UUID.randomUUID(), "PAY-TOL-HIGH", "Above 2%+200p", EntryType.PAYMENT,
                100_000L, baseTime, List.of(), "INR");

        when(ledgerFacade.findEntriesForReconciliation(any(), any(), any()))
                .thenReturn(List.of(withinCapJournal, beyondCapJournal));
        when(ledgerFacade.findEntryByReferenceId("PAY-TOL-OK")).thenReturn(Optional.of(withinCapJournal));
        when(ledgerFacade.findEntryByReferenceId("PAY-TOL-HIGH")).thenReturn(Optional.of(beyondCapJournal));

        // 200 bps * 100_000 / 10_000 + 200 = 2_200 paise max tolerance.
        // 2_100 shortfall passes Pass 2; 2_360 shortfall (previously auto-matched under 3%+500p) must become a BREAK.
        ReconciliationBatchSummary summary = engine.processJsonBatch(
                "BATCH-TOL-69",
                "RAZORPAY",
                "sha-tol-69",
                List.of(
                        new SettlementBatchItemInput("PAY-TOL-OK", 97_900L, 2_100L, "INR",
                                baseTime.plus(1, ChronoUnit.HOURS), "PG/PAY-TOL-OK"),
                        new SettlementBatchItemInput("PAY-TOL-HIGH", 97_640L, 2_360L, "INR",
                                baseTime.plus(1, ChronoUnit.HOURS), "PG/PAY-TOL-HIGH")
                ),
                "ops.alice"
        );

        assertThat(summary.matchedFeeAdjustedCount()).isEqualTo(1);
        assertThat(summary.breakCount()).isEqualTo(1);
        assertThat(summary.breaks().get(0).breakReason())
                .isEqualTo(BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE);
    }
}
