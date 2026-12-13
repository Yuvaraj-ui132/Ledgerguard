package com.ledgerguard.ledger;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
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
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LedgerCurrencyBoundaryTest {

    private AccountRepository accountRepository;
    private JournalEntryRepository journalEntryRepository;
    private JournalPostingRepository journalPostingRepository;
    private JournalReversalRequestRepository reversalRequestRepository;
    private OutboxPublisher outboxPublisher;
    private AuditRecorder auditRecorder;
    private LedgerService ledgerService;

    @BeforeEach
    void setUp() {
        accountRepository = mock(AccountRepository.class);
        journalEntryRepository = mock(JournalEntryRepository.class);
        journalPostingRepository = mock(JournalPostingRepository.class);
        reversalRequestRepository = mock(JournalReversalRequestRepository.class);
        outboxPublisher = mock(OutboxPublisher.class);
        auditRecorder = mock(AuditRecorder.class);

        ledgerService = new LedgerService(
                accountRepository,
                journalEntryRepository,
                journalPostingRepository,
                outboxPublisher,
                auditRecorder,
                new AuditHelper(),
                reversalRequestRepository
        );
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsJournalMixingAccountsWithDifferentCurrencies() {
        AccountEntity inrClearing = account("INR-CLG", AccountType.ASSET, "INR");
        AccountEntity usdPayable = account("USD-PAY", AccountType.LIABILITY, "USD");

        when(journalEntryRepository.existsByReferenceId("PAY-MIXED-1")).thenReturn(false);
        when(accountRepository.findAllByIdInOrderByIdAsc(anyList())).thenReturn(List.of(inrClearing, usdPayable));

        assertThatThrownBy(() -> ledgerService.postJournalEntry(new PostJournalCommand(
                "PAY-MIXED-1",
                "Attempt cross-currency posting",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(inrClearing.getId(), PostingDirection.DEBIT, 10_000L),
                        new PostingCommand(usdPayable.getId(), PostingDirection.CREDIT, 10_000L)
                )
        )))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Cross-currency");

        verifyNoInteractions(journalPostingRepository, outboxPublisher, auditRecorder);
    }

    @Test
    void rejectsJournalWhoseExplicitCurrencyDiffersFromAccountCurrency() {
        AccountEntity inrClearing = account("INR-CLG", AccountType.ASSET, "INR");
        AccountEntity inrPayable = account("INR-PAY", AccountType.LIABILITY, "INR");

        when(journalEntryRepository.existsByReferenceId("PAY-CURR-HDR")).thenReturn(false);
        when(accountRepository.findAllByIdInOrderByIdAsc(anyList())).thenReturn(List.of(inrClearing, inrPayable));

        assertThatThrownBy(() -> ledgerService.postJournalEntry(new PostJournalCommand(
                "PAY-CURR-HDR",
                "Header claims USD on INR accounts",
                EntryType.PAYMENT,
                "USD",
                "svc.ingestion",
                List.of(
                        new PostingCommand(inrClearing.getId(), PostingDirection.DEBIT, 10_000L),
                        new PostingCommand(inrPayable.getId(), PostingDirection.CREDIT, 10_000L)
                )
        )))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("USD")
                .hasMessageContaining("INR");

        assertThatThrownBy(() -> ledgerService.postJournalEntry(new PostJournalCommand(
                "PAY-CURR-LEG",
                "Leg claims EUR while sibling leg claims INR",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(inrClearing.getId(), PostingDirection.DEBIT, 10_000L, "INR"),
                        new PostingCommand(inrPayable.getId(), PostingDirection.CREDIT, 10_000L, "EUR")
                )
        )))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Cross-currency");
    }

    @Test
    void persistsNonInrSingleCurrencyAndPropagatesCurrencyOnReversal() {
        AccountEntity usdClearing = account("USD-CLG", AccountType.ASSET, "USD");
        AccountEntity usdPayable = account("USD-PAY", AccountType.LIABILITY, "USD");
        usdClearing.setAllowOverdraft(true);

        UUID originalId = UUID.randomUUID();
        UUID reversalId = UUID.randomUUID();

        when(journalEntryRepository.existsByReferenceId(any())).thenReturn(false);
        when(accountRepository.findAllByIdInOrderByIdAsc(anyList())).thenReturn(List.of(usdClearing, usdPayable));
        when(journalEntryRepository.save(any())).thenAnswer(inv -> {
            JournalEntryEntity saved = inv.getArgument(0);
            if (saved.getId() == null) {
                ReflectionTestUtils.setField(saved, "id",
                        saved.getEntryType() == EntryType.REVERSAL ? reversalId : originalId);
            }
            return saved;
        });
        when(journalPostingRepository.saveAll(anyList())).thenAnswer(inv -> {
            List<JournalPostingEntity> list = inv.getArgument(0);
            for (JournalPostingEntity entity : list) {
                ReflectionTestUtils.setField(entity, "id", UUID.randomUUID());
            }
            return list;
        });

        PostedJournalResult posted = ledgerService.postJournalEntry(new PostJournalCommand(
                "PAY-USD-1",
                "Single-currency USD capture",
                EntryType.PAYMENT,
                "USD",
                "svc.ingestion",
                List.of(
                        new PostingCommand(usdClearing.getId(), PostingDirection.DEBIT, 25_000L, "USD"),
                        new PostingCommand(usdPayable.getId(), PostingDirection.CREDIT, 25_000L, "USD")
                )
        ));
        assertThat(posted.journalEntryId()).isEqualTo(originalId);

        JournalEntryEntity storedOriginal = new JournalEntryEntity(
                "PAY-USD-1",
                "Single-currency USD capture",
                EntryType.PAYMENT,
                "USD",
                JournalStatus.POSTED,
                "svc.ingestion",
                Instant.now()
        );
        ReflectionTestUtils.setField(storedOriginal, "id", originalId);
        List<JournalPostingEntity> storedPostings = List.of(
                new JournalPostingEntity(originalId, usdClearing.getId(), PostingDirection.DEBIT, 25_000L, "USD", Instant.now()),
                new JournalPostingEntity(originalId, usdPayable.getId(), PostingDirection.CREDIT, 25_000L, "USD", Instant.now())
        );

        UUID requestId = UUID.randomUUID();
        JournalReversalRequestEntity pendingReq = new JournalReversalRequestEntity(
                originalId, "USD refund", ReversalRequestStatus.PENDING, "ops.alice", Instant.now());
        ReflectionTestUtils.setField(pendingReq, "id", requestId);

        when(journalEntryRepository.findByReferenceIdIgnoreCase("REV-rev-usd-1")).thenReturn(Optional.empty());
        when(journalEntryRepository.findByIdForUpdate(originalId)).thenReturn(Optional.of(storedOriginal));
        when(journalEntryRepository.existsByReversedJournalId(originalId)).thenReturn(false);
        when(reversalRequestRepository.findByIdForUpdate(requestId)).thenReturn(Optional.of(pendingReq));
        when(journalPostingRepository.findByJournalEntryIdIn(List.of(originalId))).thenReturn(storedPostings);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("lead.bob", "N/A", List.of())
        );
        ledgerService.approveReversal(requestId, "rev-usd-1");

        assertThat(usdClearing.getBalancePaise()).isZero();
        assertThat(usdPayable.getBalancePaise()).isZero();

        ArgumentCaptor<JournalEntryEntity> entryCaptor = ArgumentCaptor.forClass(JournalEntryEntity.class);
        verify(journalEntryRepository, atLeastOnce()).save(entryCaptor.capture());
        assertThat(entryCaptor.getAllValues())
                .anySatisfy(e -> {
                    assertThat(e.getEntryType()).isEqualTo(EntryType.REVERSAL);
                    assertThat(e.getCurrency()).isEqualTo("USD");
                });

        JournalEntryEntity storedReversal = new JournalEntryEntity(
                "REV-rev-usd-1",
                "Reversal",
                EntryType.REVERSAL,
                "USD",
                JournalStatus.POSTED,
                originalId,
                "USD refund",
                "lead.bob",
                Instant.now()
        );
        ReflectionTestUtils.setField(storedReversal, "id", reversalId);
        when(journalEntryRepository.findByReferenceIdIgnoreCase("REV-rev-usd-1"))
                .thenReturn(Optional.of(storedReversal));
        when(journalPostingRepository.findByJournalEntryIdIn(List.of(reversalId)))
                .thenReturn(List.of(
                        new JournalPostingEntity(reversalId, usdClearing.getId(), PostingDirection.CREDIT, 25_000L, "USD", Instant.now()),
                        new JournalPostingEntity(reversalId, usdPayable.getId(), PostingDirection.DEBIT, 25_000L, "USD", Instant.now())
                ));
        Optional<JournalEntryView> revView = ledgerService.findEntryByReferenceId("REV-rev-usd-1");
        assertThat(revView).isPresent();
        assertThat(revView.get().currency()).isEqualTo("USD");
    }

    @Test
    void rejectsSelfReversalBySameActorIncludingCaseWhitespaceVariants() {
        UUID originalId = UUID.randomUUID();
        JournalEntryEntity storedOriginal = new JournalEntryEntity(
                "PAY-SELF-1",
                "Self reversal attempt",
                EntryType.PAYMENT,
                "INR",
                JournalStatus.POSTED,
                "lead.bob",
                Instant.now()
        );
        ReflectionTestUtils.setField(storedOriginal, "id", originalId);

        UUID requestId = UUID.randomUUID();
        JournalReversalRequestEntity pendingReq = new JournalReversalRequestEntity(
                originalId, "Unilateral reversal", ReversalRequestStatus.PENDING, "ops.alice", Instant.now());
        ReflectionTestUtils.setField(pendingReq, "id", requestId);

        when(journalEntryRepository.findByReferenceIdIgnoreCase("REV-rev-self-1")).thenReturn(Optional.empty());
        when(journalEntryRepository.findByIdForUpdate(originalId)).thenReturn(Optional.of(storedOriginal));
        when(journalEntryRepository.existsByReversedJournalId(originalId)).thenReturn(false);
        when(reversalRequestRepository.findByIdForUpdate(requestId)).thenReturn(Optional.of(pendingReq));

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(" LEAD.BOB ", "N/A", List.of())
        );

        assertThatThrownBy(() -> ledgerService.approveReversal(requestId, "rev-self-1"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Two-person separation");

        verifyNoInteractions(journalPostingRepository, outboxPublisher, auditRecorder);
    }

    @Test
    void rejectsJournalExceeding100PostingsAndDescriptionExceeding2000Chars() {
        List<PostingCommand> tooManyPostings = new java.util.ArrayList<>(101);
        for (int i = 0; i < 100; i++) {
            tooManyPostings.add(new PostingCommand(UUID.randomUUID(), PostingDirection.DEBIT, 10L));
        }
        tooManyPostings.add(new PostingCommand(UUID.randomUUID(), PostingDirection.CREDIT, 1_000L));

        assertThatThrownBy(() -> ledgerService.postJournalEntry(new PostJournalCommand(
                "PAY-OVER-POSTINGS",
                "Too many postings",
                EntryType.PAYMENT,
                "svc.ingestion",
                tooManyPostings
        )))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("100");

        assertThatThrownBy(() -> ledgerService.postJournalEntry(new PostJournalCommand(
                "PAY-OVER-DESC",
                "d".repeat(2_001),
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(UUID.randomUUID(), PostingDirection.DEBIT, 1_000L),
                        new PostingCommand(UUID.randomUUID(), PostingDirection.CREDIT, 1_000L)
                )
        )))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2000");

        verifyNoInteractions(accountRepository, journalPostingRepository, outboxPublisher, auditRecorder);
    }

    private AccountEntity account(String code, AccountType type, String currency) {
        AccountEntity entity = new AccountEntity(code, code, type, currency, false, Instant.now());
        ReflectionTestUtils.setField(entity, "id", UUID.randomUUID());
        return entity;
    }
}
