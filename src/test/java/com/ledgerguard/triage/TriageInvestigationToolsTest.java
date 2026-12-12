package com.ledgerguard.triage;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TriageInvestigationToolsTest {

    private ReconciliationFacade reconciliationFacade;
    private LedgerFacade ledgerFacade;
    private BreakMemoryService breakMemoryService;
    private PiiRedactor piiRedactor;
    private TriageInvestigationTools tools;

    @BeforeEach
    void setUp() {
        reconciliationFacade = mock(ReconciliationFacade.class);
        ledgerFacade = mock(LedgerFacade.class);
        breakMemoryService = mock(BreakMemoryService.class);
        piiRedactor = new PiiRedactor();
        tools = new TriageInvestigationTools(
                reconciliationFacade,
                ledgerFacade,
                breakMemoryService,
                piiRedactor
        );
    }

    @Test
    void piiRedactorScrubsFormattedAadhaarAlongsideCardPanPhoneAndEmail() {
        String raw = "Email: alice.doe@example.com | Phone: +91 98765 43210 | PAN: ABCDE1234F "
                + "| Card: 4111-2222-3333-4444 | Aadhaar: 1234 5678 9012 / 9876-5432-1098";

        String redacted = piiRedactor.redact(raw);

        assertThat(redacted)
                .doesNotContain("alice.doe@example.com")
                .doesNotContain("98765 43210")
                .doesNotContain("ABCDE1234F")
                .doesNotContain("4111-2222-3333-4444")
                .doesNotContain("1234 5678 9012")
                .doesNotContain("9876-5432-1098")
                .contains("[REDACTED_EMAIL]")
                .contains("[REDACTED_PHONE]")
                .contains("[REDACTED_PAN]")
                .contains("[REDACTED_NUMBER]");
    }

    @Test
    void allToolMethodsRedactPiiBeforeReturningDataToLlm() {
        UUID breakId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();
        Instant now = Instant.now();

        when(reconciliationFacade.findBreakById(breakId)).thenReturn(Optional.of(new ReconciliationBreakView(
                breakId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "RAZORPAY_customer@example.com",
                "REF_ABCDE1234F",
                24_410L,
                590L,
                "INR",
                now,
                "Aadhaar 1234 5678 9012 Card 4111 2222 3333 4444 Phone +91 9876543210",
                journalId,
                BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE,
                -590L,
                BreakStatus.OPEN,
                now,
                null
        )));

        when(ledgerFacade.findEntryByReferenceId("REF-1")).thenReturn(Optional.of(new JournalEntryView(
                journalId,
                "PAY-alice@example.com",
                "Merchant PAN ABCDE1234F settlement",
                EntryType.PAYMENT,
                25_000L,
                now,
                List.of(),
                "INR"
        )));

        when(ledgerFacade.listAccounts()).thenReturn(List.of(new AccountView(
                accountId,
                "MERCH-ABCDE1234F",
                "Merchant Payable bob@example.com 98765 43210",
                AccountType.LIABILITY,
                "INR",
                100_000L,
                false,
                now
        )));

        when(breakMemoryService.findSimilarPrecedents(anyString(), anyString(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of(new ResolvedBreakPrecedent(
                        UUID.randomUUID(),
                        breakId,
                        "HDFC_ops@bank.in",
                        BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE.name(),
                        "Aadhaar 1234-5678-9012 settlement fee",
                        "POST_FEE_ADJUSTMENT",
                        accountId,
                        UUID.randomUUID(),
                        "Approved by PAN ABCDE1234F",
                        0.92
                )));

        ReconciliationBreakView breakView = tools.getBreakDetails(breakId);
        assertThat(breakView.sourceProvider()).doesNotContain("customer@example.com").contains("[REDACTED_EMAIL]");
        assertThat(breakView.externalReference()).doesNotContain("ABCDE1234F").contains("[REDACTED_PAN]");
        assertThat(breakView.rawNarration())
                .doesNotContain("1234 5678 9012")
                .doesNotContain("4111 2222 3333 4444")
                .doesNotContain("9876543210");

        JournalEntryView journalView = tools.getCandidateJournalByReference("REF-1");
        assertThat(journalView.referenceId()).doesNotContain("alice@example.com").contains("[REDACTED_EMAIL]");
        assertThat(journalView.description()).doesNotContain("ABCDE1234F").contains("[REDACTED_PAN]");

        List<AccountView> accounts = tools.listLedgerAccounts();
        assertThat(accounts).hasSize(1);
        assertThat(accounts.get(0).code()).doesNotContain("ABCDE1234F").contains("[REDACTED_PAN]");
        assertThat(accounts.get(0).name())
                .doesNotContain("bob@example.com")
                .doesNotContain("98765 43210");

        List<ResolvedBreakPrecedent> precedents = tools.findSimilarResolvedBreaks(
                "HDFC_alice@bank.in",
                BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE.name(),
                "UPI phone +91 9876543210 card 4111-2222-3333-4444"
        );
        ArgumentCaptor<String> providerCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> narrationCaptor = ArgumentCaptor.forClass(String.class);
        verify(breakMemoryService).findSimilarPrecedents(
                providerCaptor.capture(),
                anyString(),
                narrationCaptor.capture(),
                anyInt(),
                anyDouble()
        );
        assertThat(providerCaptor.getValue()).doesNotContain("alice@bank.in");
        assertThat(narrationCaptor.getValue())
                .doesNotContain("9876543210")
                .doesNotContain("4111-2222-3333-4444");

        assertThat(precedents).hasSize(1);
        assertThat(precedents.get(0).provider()).doesNotContain("ops@bank.in").contains("[REDACTED_EMAIL]");
        assertThat(precedents.get(0).normalizedPattern()).doesNotContain("1234-5678-9012").contains("[REDACTED_NUMBER]");
        assertThat(precedents.get(0).rationale()).doesNotContain("ABCDE1234F").contains("[REDACTED_PAN]");
    }
}
