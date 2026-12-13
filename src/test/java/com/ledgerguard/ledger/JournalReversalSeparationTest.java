package com.ledgerguard.ledger;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JournalReversalSeparationTest {

    private AccountRepository accountRepository;
    private JournalEntryRepository journalEntryRepository;
    private JournalPostingRepository journalPostingRepository;
    private LedgerService ledgerService;

    @BeforeEach
    void setUp() {
        accountRepository = mock(AccountRepository.class);
        journalEntryRepository = mock(JournalEntryRepository.class);
        journalPostingRepository = mock(JournalPostingRepository.class);
        ledgerService = new LedgerService(
                accountRepository,
                journalEntryRepository,
                journalPostingRepository,
                mock(OutboxPublisher.class),
                mock(AuditRecorder.class),
                new AuditHelper()
        );
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsAdjustmentReversalWithoutDistinctSecondApproverAndPermitsTwoActorReversal() {
        UUID originalId = UUID.randomUUID();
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

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "admin.dave",
                "N/A",
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))
        ));

        // 1. Missing secondApprover -> 422
        assertThatThrownBy(() -> ledgerService.reverseJournal(originalId, "Unilateral checker reversal", "rev-adj-1"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("distinct second approver");

        // 2. secondApprover == reversing actor -> 422
        assertThatThrownBy(() -> ledgerService.reverseJournal(originalId, "Self co-sign", "rev-adj-2", "admin.dave"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("must be distinct from reversing actor");

        // 3. secondApprover == original adjustment creator -> 422
        assertThatThrownBy(() -> ledgerService.reverseJournal(originalId, "Creator co-sign", "rev-adj-3", "lead.bob"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("must be distinct from original journal creator");

        // 4. Distinct secondApprover (senior.priya != admin.dave && != lead.bob) -> succeeds
        JournalEntryResponse reversed = ledgerService.reverseJournal(
                originalId,
                "Two-actor verified adjustment reversal",
                "rev-adj-4",
                "senior.priya"
        );
        assertThat(reversed.entryType()).isEqualTo(EntryType.REVERSAL);
        assertThat(reversed.reversedJournalId()).isEqualTo(originalId);
    }
}
