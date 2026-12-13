package com.ledgerguard.reconciliation;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalReversedEvent;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import com.ledgerguard.shared.ConflictException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
    private AuditRecorder auditRecorder;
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

        auditRecorder = mock(AuditRecorder.class);

        engine = new ReconciliationEngineService(
                batchRepository,
                itemRepository,
                breakRepository,
                new SettlementCsvParser(),
                ledgerFacade,
                outboxPublisher,
                auditRecorder,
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
    void detectsOnlyPendingOrResolvedSiblingsAndDoesNotBlockOriginalBreakWhenOpenDuplicateCopyExists() {
        UUID originalBreakId = UUID.randomUUID();
        when(itemRepository.existsMatchedSettlementForProviderReference("RAZORPAY", "pay-1"))
                .thenReturn(false);
        when(breakRepository.existsSiblingBreakForProviderReferenceInStatus(
                eq("RAZORPAY"),
                eq("pay-1"),
                eq(List.of(BreakStatus.PENDING_APPROVAL, BreakStatus.RESOLVED)),
                eq(originalBreakId)))
                .thenReturn(false, true);

        // An OPEN DUPLICATE_SETTLEMENT sibling copy does NOT block the original break from advancing
        assertThat(engine.hasSettledOrPendingDuplicate(originalBreakId, "RAZORPAY", "pay-1")).isFalse();
        // A PENDING_APPROVAL or RESOLVED sibling DOES block
        assertThat(engine.hasSettledOrPendingDuplicate(originalBreakId, "RAZORPAY", "pay-1")).isTrue();
    }

    @Test
    void dismissDuplicateTransitionsDuplicateBreakToDismissedAndAuditsAction() {
        UUID dupBreakId = UUID.randomUUID();
        UUID batchId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID feeBreakId = UUID.randomUUID();

        ReconciliationBreakEntity dupBreak = new ReconciliationBreakEntity(
                batchId, itemId, null, BreakReason.DUPLICATE_SETTLEMENT, 25_000L, Instant.now());
        ReflectionTestUtils.setField(dupBreak, "id", dupBreakId);

        ReconciliationBreakEntity nonDupBreak = new ReconciliationBreakEntity(
                batchId, itemId, UUID.randomUUID(), BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE, -590L, Instant.now());
        ReflectionTestUtils.setField(nonDupBreak, "id", feeBreakId);

        SettlementItemEntity item = new SettlementItemEntity(
                batchId, 1, "RZP_DUP_01", 25_000L, 0L, "INR", Instant.now(), "DUP SETTLEMENT");
        ReflectionTestUtils.setField(item, "id", itemId);
        SettlementBatchEntity batch = new SettlementBatchEntity(
                "BATCH-DUP-1", "RAZORPAY_SETTLEMENT", "b".repeat(64), 1, "ops.alice", Instant.now());
        ReflectionTestUtils.setField(batch, "id", batchId);

        when(breakRepository.findByIdForUpdate(dupBreakId)).thenReturn(Optional.of(dupBreak));
        when(breakRepository.findByIdForUpdate(feeBreakId)).thenReturn(Optional.of(nonDupBreak));
        when(breakRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(itemRepository.findById(itemId)).thenReturn(Optional.of(item));
        when(batchRepository.findById(batchId)).thenReturn(Optional.of(batch));

        // Non-duplicate break cannot be dismissed via dismiss-duplicate
        assertThatThrownBy(() -> engine.dismissDuplicateBreak(feeBreakId))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("DUPLICATE_SETTLEMENT");

        ReconciliationBreakView dismissed = engine.dismissDuplicateBreak(dupBreakId);
        assertThat(dismissed.status()).isEqualTo(BreakStatus.DISMISSED);
        assertThat(dismissed.resolvedAt()).isNotNull();

        ArgumentCaptor<Object> auditCaptor = ArgumentCaptor.forClass(Object.class);
        verify(auditRecorder).recordEvent(
                eq("RECONCILIATION_BREAK_DISMISSED"),
                eq("RECONCILIATION_BREAK"),
                eq(dupBreakId),
                auditCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> auditPayload = (Map<String, Object>) auditCaptor.getValue();
        assertThat(auditPayload)
                .containsEntry("newStatus", "DISMISSED")
                .containsEntry("externalReference", "RZP_DUP_01");

        // Re-dismissing terminal DISMISSED break -> 409 ConflictException
        assertThatThrownBy(() -> engine.dismissDuplicateBreak(dupBreakId))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("terminal status");
    }

    @Test
    void rejectsUnlistedProviderAndNormalizesCaseTrimmedProvider() {
        assertThatThrownBy(() -> engine.processJsonBatch(
                "BATCH-BAD-PROV",
                "razorpay2",
                null,
                List.of(new SettlementBatchItemInput("TXN-BAD-1", 10_000L, 0L, "INR", Instant.now(), "BAD PROVIDER")),
                "ops.alice"
        ))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Unsupported settlement sourceProvider")
                .hasMessageContaining("razorpay2");

        ReconciliationBatchSummary normalizedBatch = engine.processJsonBatch(
                "BATCH-NORM-PROV",
                "  razorpay ",
                null,
                List.of(new SettlementBatchItemInput("TXN-NORM-1", 10_000L, 0L, "INR", Instant.now(), "NORMALIZED")),
                "ops.alice"
        );
        assertThat(normalizedBatch.sourceProvider()).isEqualTo("RAZORPAY");
    }

    @Test
    void reopensMatchedSettlementItemAndRaisesOpenBreakWhenPaymentJournalIsReversed() {
        UUID reversedJournalId = UUID.randomUUID();
        UUID batchId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();

        SettlementItemEntity matchedItem = new SettlementItemEntity(
                batchId, 1, "PAY-MATCHED-REOPEN", 40_000L, 0L, "INR", Instant.now(), "RAZORPAY MATCHED TXN");
        ReflectionTestUtils.setField(matchedItem, "id", itemId);
        matchedItem.setMatchStatus(MatchStatus.MATCHED_EXACT);
        matchedItem.setMatchedJournalEntryId(reversedJournalId);

        when(itemRepository.findMatchedItemsForReversedJournal(reversedJournalId, "PAY-MATCHED-REOPEN"))
                .thenReturn(List.of(matchedItem));
        when(breakRepository.findBySettlementItemId(itemId)).thenReturn(Optional.empty());
        when(breakRepository.save(any())).thenAnswer(inv -> {
            ReconciliationBreakEntity saved = inv.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", breakId);
            return saved;
        });
        when(batchRepository.findById(batchId)).thenReturn(Optional.empty());

        engine.onJournalReversed(new JournalReversedEvent(
                reversedJournalId,
                UUID.randomUUID(),
                "PAY-MATCHED-REOPEN",
                EntryType.PAYMENT,
                "Customer refund after settlement",
                Instant.now()
        ));

        assertThat(matchedItem.getMatchStatus()).isEqualTo(MatchStatus.BREAK);
        assertThat(matchedItem.getMatchedJournalEntryId()).isNull();
        assertThat(matchedItem.getMatchNotes()).contains("PAY-MATCHED-REOPEN").contains("Customer refund after settlement");

        ArgumentCaptor<ReconciliationBreakEntity> breakCaptor = ArgumentCaptor.forClass(ReconciliationBreakEntity.class);
        verify(breakRepository).save(breakCaptor.capture());
        assertThat(breakCaptor.getValue().getStatus()).isEqualTo(BreakStatus.OPEN);
        assertThat(breakCaptor.getValue().getBreakReason()).isEqualTo(BreakReason.MISSING_INTERNAL_ENTRY);
        assertThat(breakCaptor.getValue().getVariancePaise()).isEqualTo(40_000L);

        verify(auditRecorder).recordEvent(
                eq("RECONCILIATION_BREAK_REOPENED"),
                eq("RECONCILIATION_BREAK"),
                eq(breakId),
                any()
        );
    }

    @Test
    void detectsDuplicateAcrossProviderAliasesWhileKeepingUnrelatedProvidersIndependent() {
        when(breakRepository.findProviderReferenceKeysByBreakStatusIn(anyList()))
                .thenReturn(Set.of("razorpay_settlement|rzp-alias-01", "hdfc_nodal|hdfc-alias-01"));

        // Alias pair 1: stored razorpay_settlement -> incoming RAZORPAY flags DUPLICATE_SETTLEMENT
        ReconciliationBatchSummary rzpAlias = engine.processJsonBatch(
                "BATCH-ALIAS-RZP",
                "RAZORPAY",
                null,
                List.of(new SettlementBatchItemInput(
                        "RZP-ALIAS-01", 15_000L, 0L, "INR", Instant.now(), "ALIAS CHECK")),
                "ops.alice"
        );
        assertThat(rzpAlias.breaks()).hasSize(1);
        assertThat(rzpAlias.breaks().get(0).breakReason()).isEqualTo(BreakReason.DUPLICATE_SETTLEMENT);

        // Alias pair 2: stored hdfc_nodal -> incoming HDFC_CMS flags DUPLICATE_SETTLEMENT
        ReconciliationBatchSummary hdfcAlias = engine.processJsonBatch(
                "BATCH-ALIAS-HDFC",
                "HDFC_CMS",
                null,
                List.of(new SettlementBatchItemInput(
                        "HDFC-ALIAS-01", 15_000L, 0L, "INR", Instant.now(), "HDFC ALIAS CHECK")),
                "ops.alice"
        );
        assertThat(hdfcAlias.breaks()).hasSize(1);
        assertThat(hdfcAlias.breaks().get(0).breakReason()).isEqualTo(BreakReason.DUPLICATE_SETTLEMENT);

        // Unrelated provider (STRIPE) with same reference stays MISSING_INTERNAL_ENTRY (not DUPLICATE_SETTLEMENT)
        ReconciliationBatchSummary unrelatedProvider = engine.processJsonBatch(
                "BATCH-UNREL-STRIPE",
                "STRIPE",
                null,
                List.of(new SettlementBatchItemInput(
                        "RZP-ALIAS-01", 15_000L, 0L, "INR", Instant.now(), "STRIPE SEPARATE")),
                "ops.alice"
        );
        assertThat(unrelatedProvider.breaks()).hasSize(1);
        assertThat(unrelatedProvider.breaks().get(0).breakReason()).isEqualTo(BreakReason.MISSING_INTERNAL_ENTRY);

        // hasSettledOrPendingDuplicate canonicalizes alias to canonical provider key before repository checks
        UUID currentBreakId = UUID.randomUUID();
        when(itemRepository.existsMatchedSettlementForProviderReference("RAZORPAY", "ref-canon-1"))
                .thenReturn(false);
        when(breakRepository.existsSiblingBreakForProviderReferenceInStatus(
                eq("RAZORPAY"),
                eq("ref-canon-1"),
                eq(List.of(BreakStatus.PENDING_APPROVAL, BreakStatus.RESOLVED)),
                eq(currentBreakId)))
                .thenReturn(true);

        assertThat(engine.hasSettledOrPendingDuplicate(currentBreakId, "RAZORPAY_SETTLEMENT", "ref-canon-1"))
                .isTrue();
    }

    @Test
    void reopenBreakFromReversedAdjustmentTransitionsResolvedBreakToOpenWithoutOpeningGeneralTransition() {
        UUID batchId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();
        UUID originalJournalId = UUID.randomUUID();
        UUID reversalJournalId = UUID.randomUUID();

        ReconciliationBreakEntity resolvedBreak = new ReconciliationBreakEntity(
                batchId,
                itemId,
                null,
                BreakReason.MISSING_INTERNAL_ENTRY,
                10_000L,
                Instant.now().minusSeconds(300)
        );
        ReflectionTestUtils.setField(resolvedBreak, "id", breakId);
        resolvedBreak.setStatus(BreakStatus.RESOLVED);
        resolvedBreak.setResolvedAt(Instant.now().minusSeconds(120));

        SettlementItemEntity item = new SettlementItemEntity(
                batchId,
                1,
                "RZP-REV-ADJ-1",
                10_000L,
                0L,
                "INR",
                Instant.now().minusSeconds(300),
                "RAZORPAY FEE ADJUSTMENT"
        );
        ReflectionTestUtils.setField(item, "id", itemId);

        when(breakRepository.findByIdForUpdate(breakId)).thenReturn(Optional.of(resolvedBreak));
        when(itemRepository.findById(itemId)).thenReturn(Optional.of(item));
        when(breakRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // Direct RESOLVED -> OPEN transition via general transitionBreakStatus must remain forbidden
        assertThatThrownBy(() -> engine.transitionBreakStatus(breakId, BreakStatus.RESOLVED, BreakStatus.OPEN))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("Invalid break status transition");

        boolean reopened = engine.reopenBreakFromReversedAdjustment(
                breakId,
                originalJournalId,
                reversalJournalId,
                "Reversed mistaken adjustment"
        );

        assertThat(reopened).isTrue();
        assertThat(resolvedBreak.getStatus()).isEqualTo(BreakStatus.OPEN);
        assertThat(resolvedBreak.getResolvedAt()).isNull();
        verify(breakRepository).save(resolvedBreak);
        verify(auditRecorder).recordEvent(
                eq("RECONCILIATION_BREAK_REOPENED"),
                eq("RECONCILIATION_BREAK"),
                eq(breakId),
                any()
        );
    }

    @Test
    void hasSettledOrPendingDuplicateAllowsUnlistedStoredProviderWhileProcessBatchEnforcesAllowlist() {
        UUID currentBreakId = UUID.randomUUID();
        when(itemRepository.existsMatchedSettlementForProviderReference("LEGACY_GATEWAY", "LEG-1"))
                .thenReturn(false);
        when(breakRepository.existsSiblingBreakForProviderReferenceInStatus(
                eq("LEGACY_GATEWAY"),
                eq("LEG-1"),
                eq(List.of(BreakStatus.PENDING_APPROVAL, BreakStatus.RESOLVED)),
                eq(currentBreakId)))
                .thenReturn(true);

        assertThat(engine.hasSettledOrPendingDuplicate(currentBreakId, "legacy_gateway", "LEG-1"))
                .isTrue();

        assertThatThrownBy(() -> engine.processJsonBatch(
                "BATCH-UNLISTED-UP",
                "razorpay2",
                null,
                List.of(new SettlementBatchItemInput(
                        "LEG-1", 10_000L, 0L, "INR", Instant.now(), "UNLISTED")),
                "ops.alice"
        ))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Unsupported settlement sourceProvider");
    }

    @Test
    void reopenIgnoresDifferentMatchedJournalSharingExternalReferenceAndUpdatesBatchCountersAtomically() {
        UUID reversedJournalId = UUID.randomUUID();
        UUID otherMatchedJournalId = UUID.randomUUID();
        UUID batchId = UUID.randomUUID();
        UUID targetItemId = UUID.randomUUID();
        UUID unrelatedItemId = UUID.randomUUID();
        UUID reopenedBreakId = UUID.randomUUID();

        SettlementItemEntity targetItem = new SettlementItemEntity(
                batchId, 1, "SHARED-REF-99", 50_000L, 1_000L, "INR", Instant.now(), "FEE ADJUSTED TARGET");
        ReflectionTestUtils.setField(targetItem, "id", targetItemId);
        targetItem.setMatchStatus(MatchStatus.MATCHED_FEE_ADJUSTED);
        targetItem.setMatchedJournalEntryId(reversedJournalId);

        SettlementItemEntity unrelatedItem = new SettlementItemEntity(
                batchId, 2, "SHARED-REF-99", 50_000L, 0L, "INR", Instant.now(), "OTHER PROVIDER SAME REF");
        ReflectionTestUtils.setField(unrelatedItem, "id", unrelatedItemId);
        unrelatedItem.setMatchStatus(MatchStatus.MATCHED_EXACT);
        unrelatedItem.setMatchedJournalEntryId(otherMatchedJournalId);

        when(itemRepository.findMatchedItemsForReversedJournal(reversedJournalId, "SHARED-REF-99"))
                .thenReturn(List.of(targetItem, unrelatedItem));
        when(breakRepository.findBySettlementItemId(targetItemId)).thenReturn(Optional.empty());
        when(breakRepository.save(any())).thenAnswer(inv -> {
            ReconciliationBreakEntity saved = inv.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", reopenedBreakId);
            return saved;
        });

        int reopened = engine.reopenSettlementForReversedJournal(
                reversedJournalId,
                "SHARED-REF-99",
                "Chargeback reversal"
        );

        assertThat(reopened).isEqualTo(1);
        assertThat(targetItem.getMatchStatus()).isEqualTo(MatchStatus.BREAK);
        assertThat(unrelatedItem.getMatchStatus()).isEqualTo(MatchStatus.MATCHED_EXACT);
        assertThat(unrelatedItem.getMatchedJournalEntryId()).isEqualTo(otherMatchedJournalId);

        verify(batchRepository).applyReopenCounters(batchId, 0, 1, 0, 1);
    }
}
