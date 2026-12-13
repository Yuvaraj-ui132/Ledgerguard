package com.ledgerguard.triage;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DeterministicTriageSuspenseTest {

    private final DeterministicTriageModelClient modelClient =
            new DeterministicTriageModelClient("SUSPENSE-CLEARING");
    private final TriagePolicyGuardrailService guardrailService = new TriagePolicyGuardrailService();

    @Test
    void escalatesInsteadOfPickingUnrelatedMerchantLiabilityWhenConfiguredSuspenseIsMissing() {
        AccountView clearingAsset = account("DEMO_SETTLEMENT_CLEARING", AccountType.ASSET, "INR");
        AccountView unrelatedMerchantLiability = account("DEMO_MERCHANT_PAYABLE", AccountType.LIABILITY, "INR");
        ReconciliationBreakView missingBreak = missingBreak("INR", 25_000L);

        TriageProposalOutput proposal = modelClient.proposeResolution(
                missingBreak,
                List.of(clearingAsset, unrelatedMerchantLiability),
                null
        );

        assertThat(proposal.proposedAction()).isEqualTo(ProposedAction.ESCALATE_MANUAL_INVESTIGATION);
        assertThat(proposal.debitAccountId()).isNull();
        assertThat(proposal.creditAccountId()).isNull();
        assertThat(proposal.rationale()).contains("SUSPENSE-CLEARING");

        var evaluated = guardrailService.evaluate(
                missingBreak,
                proposal,
                List.of(clearingAsset, unrelatedMerchantLiability)
        );
        assertThat(evaluated.proposedAction()).isEqualTo(ProposedAction.ESCALATE_MANUAL_INVESTIGATION);
        assertThat(evaluated.guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);
    }

    @Test
    void usesConfiguredSuspenseAccountOnlyWhenCodeAndCurrencyMatch() {
        AccountView clearingAsset = account("DEMO_SETTLEMENT_CLEARING", AccountType.ASSET, "INR");
        AccountView unrelatedMerchantLiability = account("DEMO_MERCHANT_PAYABLE", AccountType.LIABILITY, "INR");
        AccountView configuredSuspense = account("SUSPENSE-CLEARING", AccountType.LIABILITY, "INR");
        ReconciliationBreakView inrBreak = missingBreak("INR", 25_000L);

        TriageProposalOutput inrProposal = modelClient.proposeResolution(
                inrBreak,
                List.of(clearingAsset, unrelatedMerchantLiability, configuredSuspense),
                null
        );
        assertThat(inrProposal.proposedAction()).isEqualTo(ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT);
        assertThat(inrProposal.debitAccountId()).isEqualTo(clearingAsset.id());
        assertThat(inrProposal.creditAccountId()).isEqualTo(configuredSuspense.id());

        // USD break cannot route into INR SUSPENSE-CLEARING
        ReconciliationBreakView usdBreak = missingBreak("USD", 25_000L);
        TriageProposalOutput usdProposal = modelClient.proposeResolution(
                usdBreak,
                List.of(clearingAsset, unrelatedMerchantLiability, configuredSuspense),
                null
        );
        assertThat(usdProposal.proposedAction()).isEqualTo(ProposedAction.ESCALATE_MANUAL_INVESTIGATION);
        assertThat(usdProposal.creditAccountId()).isNull();

        // Guardrail also blocks explicit cross-currency proposal
        var crossCurrencyEval = guardrailService.evaluate(
                usdBreak,
                new TriageProposalOutput(
                        ProposedAction.POST_FEE_ADJUSTMENT,
                        clearingAsset.id(),
                        configuredSuspense.id(),
                        25_000L,
                        new BigDecimal("0.9200"),
                        "Cross currency check",
                        List.of("EXT-MISS-1")
                ),
                List.of(clearingAsset, configuredSuspense)
        );
        assertThat(crossCurrencyEval.guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);
        assertThat(crossCurrencyEval.guardrailNotes()).contains("USD");
    }

    private static AccountView account(String code, AccountType type, String currency) {
        return new AccountView(UUID.randomUUID(), code, code, type, currency, 0L, false, Instant.now());
    }

    private static ReconciliationBreakView missingBreak(String currency, long amountPaise) {
        return new ReconciliationBreakView(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "RAZORPAY_SETTLEMENT",
                "EXT-MISS-1",
                amountPaise,
                0L,
                currency,
                Instant.now(),
                "Unmatched inward settlement",
                null,
                BreakReason.MISSING_INTERNAL_ENTRY,
                amountPaise,
                BreakStatus.OPEN,
                Instant.now(),
                null
        );
    }
}
