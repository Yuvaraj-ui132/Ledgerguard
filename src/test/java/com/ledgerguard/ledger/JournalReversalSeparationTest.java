package com.ledgerguard.ledger;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import com.ledgerguard.shared.ConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JournalReversalSeparationTest {

    private AccountRepository accountRepository;
    private JournalEntryRepository journalEntryRepository;
    private JournalPostingRepository journalPostingRepository;
    private JournalReversalRequestRepository reversalRequestRepository;
    private AuditRecorder auditRecorder;
    private LedgerService ledgerService;

    @BeforeEach
    void setUp() {
        accountRepository = mock(AccountRepository.class);
        journalEntryRepository = mock(JournalEntryRepository.class);
        journalPostingRepository = mock(JournalPostingRepository.class);
        reversalRequestRepository = mock(JournalReversalRequestRepository.class);
        auditRecorder = mock(AuditRecorder.class);
        ledgerService = new LedgerService(
                accountRepository,
                journalEntryRepository,
                journalPostingRepository,
                mock(OutboxPublisher.class),
                auditRecorder,
                new AuditHelper(),
                reversalRequestRepository
        );
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void enforcesAuthenticatedTwoStepReversalAcrossRequesterApproverAndOriginalCreator() {
        UUID originalId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        UUID expenseId = UUID.randomUUID();
        UUID clearingId = UUID.randomUUID();

        JournalEntryEntity adjustmentEntry = new JournalEntryEntity(
                "ADJ-BRK-1",
                "Approved fee adjustment",
                EntryType.ADJUSTMENT,
                "INR",
                JournalStatus.POSTED,
                null,
                null,
                "lead.bob",
                Instant.now()
        );
        ReflectionTestUtils.setField(adjustmentEntry, "id", originalId);

        AccountEntity expense = new AccountEntity("EXP-FEE", "Gateway Fee", AccountType.EXPENSE, "INR", false, Instant.now());
        ReflectionTestUtils.setField(expense, "id", expenseId);
        expense.setBalancePaise(590L);
        AccountEntity clearing = new AccountEntity("AST-CLR", "Clearing", AccountType.ASSET, "INR", false, Instant.now());
        ReflectionTestUtils.setField(clearing, "id", clearingId);
        clearing.setBalancePaise(10_000L);

        List<JournalPostingEntity> postings = List.of(
                new JournalPostingEntity(originalId, expenseId, PostingDirection.DEBIT, 590L, "INR", Instant.now()),
                new JournalPostingEntity(originalId, clearingId, PostingDirection.CREDIT, 590L, "INR", Instant.now())
        );

        when(journalEntryRepository.findByReferenceIdIgnoreCase(any())).thenReturn(Optional.empty());
        when(journalEntryRepository.findByIdForUpdate(originalId)).thenReturn(Optional.of(adjustmentEntry));
        when(journalEntryRepository.existsByReversedJournalId(originalId)).thenReturn(false);
        when(reversalRequestRepository.existsByJournalEntryIdAndStatus(originalId, ReversalRequestStatus.PENDING))
                .thenReturn(false);
        when(reversalRequestRepository.save(any())).thenAnswer(inv -> {
            JournalReversalRequestEntity entity = inv.getArgument(0);
            if (entity.getId() == null) {
                ReflectionTestUtils.setField(entity, "id", requestId);
            }
            return entity;
        });
        when(journalPostingRepository.findByJournalEntryIdIn(List.of(originalId))).thenReturn(postings);
        when(accountRepository.findAllByIdInOrderByIdAsc(anyList())).thenReturn(List.of(expense, clearing));
        when(journalEntryRepository.save(any())).thenAnswer(inv -> {
            JournalEntryEntity saved = inv.getArgument(0);
            if (saved.getId() == null) {
                ReflectionTestUtils.setField(saved, "id", UUID.randomUUID());
            }
            return saved;
        });
        when(journalPostingRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        // 0. Direct single-step reverseJournal(...) is disabled -> 422
        assertThatThrownBy(() -> ledgerService.reverseJournal(originalId, "Direct attempt", "rev-direct-1"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Direct single-step");

        // 1. Authenticated OPS_MAKER (ops.alice) requests reversal -> PENDING request recorded
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "ops.alice",
                "N/A",
                List.of(new SimpleGrantedAuthority("ROLE_OPS_MAKER"))
        ));
        ReversalRequestView pendingView = ledgerService.requestReversal(originalId, "Reverse duplicate adjustment");
        assertThat(pendingView.id()).isEqualTo(requestId);
        assertThat(pendingView.status()).isEqualTo(ReversalRequestStatus.PENDING);
        assertThat(pendingView.requestedBy()).isEqualTo("ops.alice");

        JournalReversalRequestEntity storedRequest = new JournalReversalRequestEntity(
                originalId,
                "Reverse duplicate adjustment",
                ReversalRequestStatus.PENDING,
                "ops.alice",
                pendingView.requestedAt()
        );
        ReflectionTestUtils.setField(storedRequest, "id", requestId);
        when(reversalRequestRepository.findByIdForUpdate(requestId)).thenReturn(Optional.of(storedRequest));

        // Duplicate PENDING reversal request -> 409 ConflictException
        when(reversalRequestRepository.existsByJournalEntryIdAndStatus(originalId, ReversalRequestStatus.PENDING))
                .thenReturn(true);
        assertThatThrownBy(() -> ledgerService.requestReversal(originalId, "Duplicate pending attempt"))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("PENDING");

        // 2. Requester attempting self-approval (ops.alice) -> 422
        assertThatThrownBy(() -> ledgerService.approveReversal(requestId, "rev-app-self"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("must be distinct from reversal requester");

        // 3. Original journal creator (lead.bob, case/whitespace variant) attempting approval -> 422
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                " LEAD.BOB ",
                "N/A",
                List.of(new SimpleGrantedAuthority("ROLE_OPS_CHECKER"))
        ));
        assertThatThrownBy(() -> ledgerService.approveReversal(requestId, "rev-app-creator"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("must be distinct from original journal creator");

        // 4. Distinct SENIOR_CHECKER / ADMIN (senior.priya != ops.alice && != lead.bob) approves -> succeeds
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "senior.priya",
                "N/A",
                List.of(new SimpleGrantedAuthority("ROLE_SENIOR_CHECKER"))
        ));
        JournalEntryResponse reversed = ledgerService.approveReversal(requestId, "rev-app-ok");
        assertThat(reversed.entryType()).isEqualTo(EntryType.REVERSAL);
        assertThat(reversed.reversedJournalId()).isEqualTo(originalId);
        assertThat(storedRequest.getStatus()).isEqualTo(ReversalRequestStatus.APPROVED);
        assertThat(storedRequest.getApprovedBy()).isEqualTo("senior.priya");

        ArgumentCaptor<Object> auditCaptor = ArgumentCaptor.forClass(Object.class);
        verify(auditRecorder).recordEvent(
                eq("JOURNAL_ENTRY_REVERSED"),
                eq("JOURNAL_ENTRY"),
                eq(reversed.journalEntryId()),
                auditCaptor.capture()
        );
        @SuppressWarnings("unchecked")
        Map<String, Object> auditPayload = (Map<String, Object>) auditCaptor.getValue();
        assertThat(auditPayload)
                .containsEntry("requestedBy", "ops.alice")
                .containsEntry("approvedBy", "senior.priya");
    }

    @Test
    void rejectReversalTransitionsPendingToRejectedAuditsEventAndPreventsDuplicateRejection() {
        UUID originalId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        JournalEntryEntity originalEntry = new JournalEntryEntity(
                "PAY-REJ-1",
                "Payment entry",
                EntryType.PAYMENT,
                "INR",
                JournalStatus.POSTED,
                null,
                null,
                "svc.ingestion",
                Instant.now()
        );
        ReflectionTestUtils.setField(originalEntry, "id", originalId);

        JournalReversalRequestEntity pendingReq = new JournalReversalRequestEntity(
                originalId,
                "Erroneous duplicate request",
                ReversalRequestStatus.PENDING,
                "admin.dave",
                Instant.now()
        );
        ReflectionTestUtils.setField(pendingReq, "id", requestId);

        when(reversalRequestRepository.findByIdForUpdate(requestId)).thenReturn(Optional.of(pendingReq));
        when(reversalRequestRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(journalEntryRepository.findById(originalId)).thenReturn(Optional.of(originalEntry));

        // Original requester (who is an authorized checker/admin) may cancel/reject their own erroneous PENDING request
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "admin.dave",
                "N/A",
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))
        ));

        ReversalRequestView rejected = ledgerService.rejectReversal(requestId, "Submitted on wrong journal");
        assertThat(rejected.status()).isEqualTo(ReversalRequestStatus.REJECTED);
        assertThat(rejected.approvedBy()).isEqualTo("admin.dave");
        assertThat(rejected.approvedAt()).isNotNull();

        ArgumentCaptor<Object> auditCaptor = ArgumentCaptor.forClass(Object.class);
        verify(auditRecorder).recordEvent(
                eq("JOURNAL_REVERSAL_REJECTED"),
                eq("JOURNAL_REVERSAL_REQUEST"),
                eq(requestId),
                auditCaptor.capture()
        );
        @SuppressWarnings("unchecked")
        Map<String, Object> auditPayload = (Map<String, Object>) auditCaptor.getValue();
        assertThat(auditPayload)
                .containsEntry("rejectedBy", "admin.dave")
                .containsEntry("rejectionReason", "Submitted on wrong journal")
                .containsEntry("status", "REJECTED");

        // Re-rejecting terminal request -> 409 ConflictException
        assertThatThrownBy(() -> ledgerService.rejectReversal(requestId, "Duplicate reject"))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("terminal status");
    }

    @Test
    void enforcesSeniorCheckerOrAdminThresholdAboveFiveThousandRupeesOnReversalApproval() {
        UUID highValueJournalId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        UUID clearingId = UUID.randomUUID();
        UUID payableId = UUID.randomUUID();

        ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
        LedgerService seniorGuardedLedger = new LedgerService(
                accountRepository,
                journalEntryRepository,
                journalPostingRepository,
                mock(OutboxPublisher.class),
                auditRecorder,
                new AuditHelper(),
                reversalRequestRepository,
                eventPublisher,
                LedgerService.DEFAULT_SENIOR_APPROVAL_THRESHOLD_PAISE
        );

        JournalEntryEntity highValuePayment = new JournalEntryEntity(
                "PAY-HIGH-6000",
                "High value ₹6,000 capture",
                EntryType.PAYMENT,
                "INR",
                JournalStatus.POSTED,
                "svc.ingestion",
                Instant.now()
        );
        ReflectionTestUtils.setField(highValuePayment, "id", highValueJournalId);

        JournalReversalRequestEntity pendingReq = new JournalReversalRequestEntity(
                highValueJournalId,
                "Refund above senior threshold",
                ReversalRequestStatus.PENDING,
                "ops.alice",
                Instant.now()
        );
        ReflectionTestUtils.setField(pendingReq, "id", requestId);

        AccountEntity clearing = new AccountEntity("CLR-HV", "Clearing", AccountType.ASSET, "INR", false, Instant.now());
        ReflectionTestUtils.setField(clearing, "id", clearingId);
        clearing.setBalancePaise(600_000L);
        AccountEntity payable = new AccountEntity("PAY-HV", "Payable", AccountType.LIABILITY, "INR", false, Instant.now());
        ReflectionTestUtils.setField(payable, "id", payableId);
        payable.setBalancePaise(600_000L);

        List<JournalPostingEntity> postings = List.of(
                new JournalPostingEntity(highValueJournalId, clearingId, PostingDirection.DEBIT, 600_000L, "INR", Instant.now()),
                new JournalPostingEntity(highValueJournalId, payableId, PostingDirection.CREDIT, 600_000L, "INR", Instant.now())
        );

        when(journalEntryRepository.findByReferenceIdIgnoreCase(any())).thenReturn(Optional.empty());
        when(reversalRequestRepository.findByIdForUpdate(requestId)).thenReturn(Optional.of(pendingReq));
        when(journalEntryRepository.findByIdForUpdate(highValueJournalId)).thenReturn(Optional.of(highValuePayment));
        when(journalEntryRepository.existsByReversedJournalId(highValueJournalId)).thenReturn(false);
        when(journalPostingRepository.findByJournalEntryIdIn(List.of(highValueJournalId))).thenReturn(postings);
        when(accountRepository.findAllByIdInOrderByIdAsc(anyList())).thenReturn(List.of(clearing, payable));
        when(journalEntryRepository.save(any())).thenAnswer(inv -> {
            JournalEntryEntity saved = inv.getArgument(0);
            if (saved.getId() == null) {
                ReflectionTestUtils.setField(saved, "id", UUID.randomUUID());
            }
            return saved;
        });
        when(journalPostingRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        // 1. Plain OPS_CHECKER cannot approve reversal above 500,000 paise (₹5,000)
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "lead.bob",
                "N/A",
                List.of(new SimpleGrantedAuthority("ROLE_OPS_CHECKER"))
        ));
        assertThatThrownBy(() -> seniorGuardedLedger.approveReversal(requestId, "rev-hv-403"))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("SENIOR_CHECKER");

        // 2. SENIOR_CHECKER succeeds and publishes JournalReversedEvent
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "senior.priya",
                "N/A",
                List.of(new SimpleGrantedAuthority("ROLE_SENIOR_CHECKER"))
        ));
        JournalEntryResponse reversed = seniorGuardedLedger.approveReversal(requestId, "rev-hv-ok");
        assertThat(reversed.entryType()).isEqualTo(EntryType.REVERSAL);
        verify(eventPublisher).publishEvent(any(JournalReversedEvent.class));
    }
}
