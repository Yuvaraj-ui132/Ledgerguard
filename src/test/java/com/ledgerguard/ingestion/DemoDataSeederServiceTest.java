package com.ledgerguard.ingestion;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.shared.AuditHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DemoDataSeederServiceTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void seedsAccountsAndPaymentsOnFirstRunAndReturnsCsvWithExpectedRows() {
        LedgerFacade ledgerFacade = mock(LedgerFacade.class);
        IdempotencyKeyRepository keyRepo = mock(IdempotencyKeyRepository.class);

        when(ledgerFacade.listAccounts()).thenReturn(List.of());
        when(ledgerFacade.createAccount(anyString(), anyString(), any(), anyString())).thenAnswer(inv -> new AccountView(
                UUID.randomUUID(), inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                inv.getArgument(3), 0L, false, Instant.now()
        ));
        when(keyRepo.existsById(anyString())).thenReturn(false);
        IdempotentIngestionService mockedIngestion = mock(IdempotentIngestionService.class);
        when(mockedIngestion.executeIdempotent(anyString(), any(), any())).thenAnswer(inv -> {
            Supplier<?> supplier = inv.getArgument(2);
            supplier.get();
            return null;
        });
        when(ledgerFacade.findEntryByReferenceId(anyString())).thenReturn(Optional.empty());
        when(ledgerFacade.postJournalEntry(any(PostJournalCommand.class))).thenAnswer(inv -> new PostedJournalResult(
                UUID.randomUUID(), "ref", null, Instant.now(), List.of()
        ));

        DemoDataSeederService seeder = new DemoDataSeederService(ledgerFacade, mockedIngestion, keyRepo, new AuditHelper());
        DemoSeedResponse response = seeder.seedDemoData();

        Profile profile = DemoDataSeederService.class.getAnnotation(Profile.class);
        assertThat(profile).isNotNull();
        assertThat(List.of(profile.value())).containsExactlyInAnyOrder("local", "dev", "test");

        assertThat(response.alreadySeeded()).isFalse();
        assertThat(response.accounts()).containsOnlyKeys(
                DemoDataSeederService.CODE_SETTLEMENT_CLEARING,
                DemoDataSeederService.CODE_GATEWAY_FEE_EXPENSE,
                DemoDataSeederService.CODE_GST_INPUT_CREDIT,
                DemoDataSeederService.CODE_MERCHANT_PAYABLE,
                DemoDataSeederService.CODE_SUSPENSE_CLEARING
        );
        assertThat(response.seededPaymentRefs()).containsExactly("RZP_TXN_901", "RZP_TXN_902", "RZP_TXN_903");
        assertThat(response.sampleRazorpayCsv())
                .contains("external_reference,settled_amount_paise,reported_fee_paise,currency,settled_at,raw_narration")
                .contains("RZP_TXN_901,10000,0,INR,")
                .contains("RZP_TXN_902,24410,590,INR,")
                .contains("RZP_TXN_999,15000,0,INR,");

        verify(ledgerFacade, times(5)).createAccount(anyString(), anyString(), any(), anyString());
        verify(ledgerFacade, times(3)).postJournalEntry(any(PostJournalCommand.class));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void reusesExistingDemoAccountsAndKeysIdempotentlyWhenAlreadySeeded() {
        LedgerFacade ledgerFacade = mock(LedgerFacade.class);
        IdempotencyKeyRepository keyRepo = mock(IdempotencyKeyRepository.class);
        IdempotentIngestionService mockedIngestion = mock(IdempotentIngestionService.class);

        when(ledgerFacade.listAccounts()).thenReturn(List.of(
                account(DemoDataSeederService.CODE_SETTLEMENT_CLEARING, AccountType.ASSET),
                account(DemoDataSeederService.CODE_GATEWAY_FEE_EXPENSE, AccountType.EXPENSE),
                account(DemoDataSeederService.CODE_GST_INPUT_CREDIT, AccountType.ASSET),
                account(DemoDataSeederService.CODE_MERCHANT_PAYABLE, AccountType.LIABILITY),
                account(DemoDataSeederService.CODE_SUSPENSE_CLEARING, AccountType.LIABILITY)
        ));
        when(keyRepo.existsById(anyString())).thenReturn(true);

        DemoDataSeederService seeder = new DemoDataSeederService(ledgerFacade, mockedIngestion, keyRepo, new AuditHelper());
        DemoSeedResponse response = seeder.seedDemoData();

        assertThat(response.alreadySeeded()).isTrue();
        assertThat(response.accounts()).hasSize(5);
        verify(ledgerFacade, never()).createAccount(anyString(), anyString(), any(), anyString());
        verify(ledgerFacade, never()).postJournalEntry(any(PostJournalCommand.class));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private static AccountView account(String code, AccountType type) {
        return new AccountView(UUID.randomUUID(), code, code, type, "INR", 0L, false, Instant.now());
    }
}
