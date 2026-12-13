package com.ledgerguard.ledger;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LedgerPaymentAllowlistTest {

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
        when(journalEntryRepository.existsByReferenceId(any())).thenReturn(false);
        when(journalEntryRepository.save(any(JournalEntryEntity.class))).thenAnswer(inv -> {
            JournalEntryEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                ReflectionTestUtils.setField(e, "id", UUID.randomUUID());
            }
            return e;
        });
        when(journalPostingRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void rejectsDisallowedPaymentDebitAccountTypes() {
        AccountEntity liability = account("LIAB-1", AccountType.LIABILITY);

        for (AccountType badDebit : List.of(
                AccountType.LIABILITY,
                AccountType.EQUITY,
                AccountType.REVENUE,
                AccountType.EXPENSE,
                AccountType.CLEARING)) {
            AccountEntity badAccount = account("BAD-DR-" + badDebit, badDebit);
            when(accountRepository.findAllByIdInOrderByIdAsc(anyList())).thenReturn(List.of(badAccount, liability));

            assertThatThrownBy(() -> ledgerService.postJournalEntry(new PostJournalCommand(
                    "PAY-BAD-DR-" + badDebit,
                    "Disallowed debit",
                    EntryType.PAYMENT,
                    "admin.dave",
                    List.of(
                            new PostingCommand(badAccount.getId(), PostingDirection.DEBIT, 1_000L),
                            new PostingCommand(liability.getId(), PostingDirection.CREDIT, 1_000L)
                    )
            ))).isInstanceOf(BusinessRuleViolationException.class)
                    .hasMessageContaining("PAYMENT DEBIT posting cannot target " + badDebit);
        }
    }

    @Test
    void rejectsDisallowedPaymentCreditAccountTypes() {
        AccountEntity asset = account("AST-1", AccountType.ASSET);

        for (AccountType badCredit : List.of(
                AccountType.ASSET,
                AccountType.EQUITY,
                AccountType.EXPENSE,
                AccountType.CLEARING)) {
            AccountEntity badAccount = account("BAD-CR-" + badCredit, badCredit);
            when(accountRepository.findAllByIdInOrderByIdAsc(anyList())).thenReturn(List.of(asset, badAccount));

            assertThatThrownBy(() -> ledgerService.postJournalEntry(new PostJournalCommand(
                    "PAY-BAD-CR-" + badCredit,
                    "Disallowed credit",
                    EntryType.PAYMENT,
                    "admin.dave",
                    List.of(
                            new PostingCommand(asset.getId(), PostingDirection.DEBIT, 1_000L),
                            new PostingCommand(badAccount.getId(), PostingDirection.CREDIT, 1_000L)
                    )
            ))).isInstanceOf(BusinessRuleViolationException.class)
                    .hasMessageContaining("PAYMENT CREDIT posting cannot target " + badCredit);
        }
    }

    @Test
    void permitsAssetDebitAndLiabilityOrRevenueCreditForPayments() {
        AccountEntity clearingAsset = account("AST-CLG", AccountType.ASSET);
        AccountEntity merchantPayable = account("LIAB-MERCH", AccountType.LIABILITY);
        AccountEntity feeRevenue = account("REV-FEE", AccountType.REVENUE);
        when(accountRepository.findAllByIdInOrderByIdAsc(anyList()))
                .thenReturn(List.of(clearingAsset, merchantPayable))
                .thenReturn(List.of(clearingAsset, feeRevenue));

        PostedJournalResult payableResult = ledgerService.postJournalEntry(new PostJournalCommand(
                "PAY-OK-LIAB",
                "Payment payable capture",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(clearingAsset.getId(), PostingDirection.DEBIT, 4_000L),
                        new PostingCommand(merchantPayable.getId(), PostingDirection.CREDIT, 4_000L)
                )
        ));

        assertThat(payableResult.entryType()).isEqualTo(EntryType.PAYMENT);
        assertThat(clearingAsset.getBalancePaise()).isEqualTo(4_000L);
        assertThat(merchantPayable.getBalancePaise()).isEqualTo(4_000L);

        PostedJournalResult revenueResult = ledgerService.postJournalEntry(new PostJournalCommand(
                "PAY-OK-REV",
                "Payment fee revenue",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(clearingAsset.getId(), PostingDirection.DEBIT, 5_000L),
                        new PostingCommand(feeRevenue.getId(), PostingDirection.CREDIT, 5_000L)
                )
        ));

        assertThat(revenueResult.entryType()).isEqualTo(EntryType.PAYMENT);
        assertThat(clearingAsset.getBalancePaise()).isEqualTo(9_000L);
        assertThat(feeRevenue.getBalancePaise()).isEqualTo(5_000L);
    }

    @Test
    void permitsExpenseDebitOnGovernedAdjustmentEntryType() {
        AccountEntity asset = account("AST-ADJ", AccountType.ASSET);
        asset.setBalancePaise(10_000L);
        AccountEntity expense = account("EXP-ADJ", AccountType.EXPENSE);
        when(accountRepository.findAllByIdInOrderByIdAsc(anyList())).thenReturn(List.of(asset, expense));

        PostedJournalResult result = ledgerService.postJournalEntry(new PostJournalCommand(
                "ADJ-EXP-OK",
                "Checker-approved MDR fee",
                EntryType.ADJUSTMENT,
                "lead.bob",
                List.of(
                        new PostingCommand(expense.getId(), PostingDirection.DEBIT, 590L),
                        new PostingCommand(asset.getId(), PostingDirection.CREDIT, 590L)
                )
        ));

        assertThat(result.entryType()).isEqualTo(EntryType.ADJUSTMENT);
        assertThat(expense.getBalancePaise()).isEqualTo(590L);
        assertThat(asset.getBalancePaise()).isEqualTo(9_410L);
    }

    private AccountEntity account(String code, AccountType type) {
        AccountEntity entity = new AccountEntity(code, code, type, "INR", false, Instant.now());
        ReflectionTestUtils.setField(entity, "id", UUID.randomUUID());
        return entity;
    }
}
