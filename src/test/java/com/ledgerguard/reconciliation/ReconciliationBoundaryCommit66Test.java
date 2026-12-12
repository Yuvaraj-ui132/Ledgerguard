package com.ledgerguard.reconciliation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import org.junit.jupiter.api.BeforeEach;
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

class ReconciliationBoundaryCommit66Test {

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

        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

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
                new AuditHelper(),
                mapper,
                new ReconciliationProperties()
        );
    }

    @Test
    void rejectsCrossCurrencyMatchingAcrossPass1Pass2AndPass3() {
        Instant baseTime = Instant.parse("2026-12-01T10:00:00Z");
        JournalEntryView inr1 = journal("PAY-CURR-1", 50_000L, baseTime, "INR");
        JournalEntryView inr2 = journal("PAY-CURR-2", 100_000L, baseTime, "INR");
        JournalEntryView inr3 = journal("PAY-CURR-3", 75_000L, baseTime, "INR");

        when(ledgerFacade.findEntriesForReconciliation(any(), any(), any()))
                .thenReturn(List.of(inr1, inr2, inr3));
        when(ledgerFacade.findEntryByReferenceId("PAY-CURR-1")).thenReturn(Optional.of(inr1));
        when(ledgerFacade.findEntryByReferenceId("PAY-CURR-2")).thenReturn(Optional.of(inr2));
        when(ledgerFacade.findEntryByReferenceId("UTR-CURR-3")).thenReturn(Optional.empty());

        ReconciliationBatchSummary summary = engine.processJsonBatch(
                "BATCH-CROSS-CURR",
                "STRIPE",
                "sha-cross-curr",
                List.of(
                        // Pass 1 exact ref & amount, wrong currency (USD != INR)
                        new SettlementBatchItemInput("PAY-CURR-1", 50_000L, 0L, "USD",
                                baseTime.plus(1, ChronoUnit.HOURS), "STRIPE/PAY-CURR-1"),
                        // Pass 2 fee-adjusted ref, wrong currency (EUR != INR)
                        new SettlementBatchItemInput("PAY-CURR-2", 97_640L, 2_360L, "EUR",
                                baseTime.plus(2, ChronoUnit.HOURS), "STRIPE/PAY-CURR-2"),
                        // Pass 3 delimited token & exact amount, wrong currency (USD != INR)
                        new SettlementBatchItemInput("UTR-CURR-3", 75_000L, 0L, "USD",
                                baseTime.plus(3, ChronoUnit.HOURS), "NEFT/PAY-CURR-3/BANK")
                ),
                "ops.alice"
        );

        assertThat(summary.matchedExactCount()).isZero();
        assertThat(summary.matchedFeeAdjustedCount()).isZero();
        assertThat(summary.matchedFuzzyCount()).isZero();
        assertThat(summary.breakCount()).isEqualTo(3);
        assertThat(summary.breaks())
                .allSatisfy(brk -> {
                    assertThat(brk.breakReason()).isEqualTo(BreakReason.MISSING_INTERNAL_ENTRY);
                    assertThat(brk.candidateJournalEntryId()).isNull();
                });
    }

    @Test
    void pass3RejectsSubstringPay1VsPay1000AndRequiresExactAmountEquality() {
        Instant baseTime = Instant.parse("2026-12-01T10:00:00Z");
        JournalEntryView pay1 = journal("PAY-1", 10_000L, baseTime, "INR");

        when(ledgerFacade.findEntriesForReconciliation(any(), any(), any()))
                .thenReturn(List.of(pay1));
        when(ledgerFacade.findEntryByReferenceId(anyString())).thenReturn(Optional.empty());

        // 1. Substring exploit: PAY-1 must NOT match narration containing PAY-1000
        ReconciliationBatchSummary substringAttempt = engine.processJsonBatch(
                "BATCH-SUBSTR-1",
                "RAZORPAY",
                "sha-substr-1",
                List.of(new SettlementBatchItemInput(
                        "UTR-SUBSTR-1",
                        10_000L,
                        0L,
                        "INR",
                        baseTime.plus(1, ChronoUnit.HOURS),
                        "NEFT/PAY-1000/HDFC"
                )),
                "ops.alice"
        );
        assertThat(substringAttempt.matchedFuzzyCount()).isZero();
        assertThat(substringAttempt.breakCount()).isEqualTo(1);
        assertThat(substringAttempt.breaks().get(0).breakReason()).isEqualTo(BreakReason.MISSING_INTERNAL_ENTRY);

        // 2. Tolerance exploit: Pass 3 must NOT match delimited token PAY-1 when settled amount differs by fee tolerance
        ReconciliationBatchSummary fuzzyToleranceAttempt = engine.processJsonBatch(
                "BATCH-FUZZY-AMT",
                "RAZORPAY",
                "sha-fuzzy-amt",
                List.of(new SettlementBatchItemInput(
                        "UTR-FUZZY-AMT",
                        9_800L,
                        200L,
                        "INR",
                        baseTime.plus(1, ChronoUnit.HOURS),
                        "NEFT/PAY-1/HDFC"
                )),
                "ops.alice"
        );
        assertThat(fuzzyToleranceAttempt.matchedFuzzyCount()).isZero();
        assertThat(fuzzyToleranceAttempt.breakCount()).isEqualTo(1);
        assertThat(fuzzyToleranceAttempt.breaks().get(0).breakReason())
                .isEqualTo(BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE);

        // 3. Exact delimited token + exact minor-unit amount + matching currency -> matches Pass 3
        ReconciliationBatchSummary exactDelimitedMatch = engine.processJsonBatch(
                "BATCH-FUZZY-OK",
                "RAZORPAY",
                "sha-fuzzy-ok",
                List.of(new SettlementBatchItemInput(
                        "UTR-FUZZY-OK",
                        10_000L,
                        0L,
                        "INR",
                        baseTime.plus(1, ChronoUnit.HOURS),
                        "NEFT/PAY-1/HDFC"
                )),
                "ops.alice"
        );
        assertThat(exactDelimitedMatch.matchedFuzzyCount()).isEqualTo(1);
        assertThat(exactDelimitedMatch.breakCount()).isZero();
    }

    private JournalEntryView journal(String ref, long amountPaise, Instant createdAt, String currency) {
        return new JournalEntryView(
                UUID.randomUUID(),
                ref,
                "Test payment " + ref,
                EntryType.PAYMENT,
                amountPaise,
                createdAt,
                List.of(),
                currency
        );
    }
}
