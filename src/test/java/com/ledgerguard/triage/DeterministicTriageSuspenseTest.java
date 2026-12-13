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

    @Test
    void selectsConfiguredClearingAndFeeAccountsNeverPickingUnrelatedGstInputCreditOrOtherAsset() {
        // Put DEMO_GST_INPUT_CREDIT & OTHER_EXPENSE *before* configured codes to prove insertion order cannot hijack selection
        AccountView unrelatedGstAsset = account("DEMO_GST_INPUT_CREDIT", AccountType.ASSET, "INR");
        AccountView configuredClearing = account("DEMO_SETTLEMENT_CLEARING", AccountType.ASSET, "INR");
        AccountView unrelatedExpense = account("AA_MISC_EXPENSE", AccountType.EXPENSE, "INR");
        AccountView configuredFee = account("DEMO_GATEWAY_FEE_EXPENSE", AccountType.EXPENSE, "INR");
        AccountView configuredSuspense = account("SUSPENSE-CLEARING", AccountType.LIABILITY, "INR");

        List<AccountView> accounts = List.of(
                unrelatedGstAsset,
                configuredClearing,
                unrelatedExpense,
                configuredFee,
                configuredSuspense
        );

        TriageProposalOutput missingProposal = modelClient.proposeResolution(missingBreak("INR", 15_000L), accounts, null);
        assertThat(missingProposal.proposedAction()).isEqualTo(ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT);
        assertThat(missingProposal.debitAccountId()).isEqualTo(configuredClearing.id());
        assertThat(missingProposal.debitAccountId()).isNotEqualTo(unrelatedGstAsset.id());
        assertThat(missingProposal.creditAccountId()).isEqualTo(configuredSuspense.id());

        TriageProposalOutput feeProposal = modelClient.proposeResolution(feeBreak("INR", -590L), accounts, null);
        assertThat(feeProposal.proposedAction()).isEqualTo(ProposedAction.POST_FEE_ADJUSTMENT);
        assertThat(feeProposal.debitAccountId()).isEqualTo(configuredFee.id());
        assertThat(feeProposal.debitAccountId()).isNotEqualTo(unrelatedExpense.id());
        assertThat(feeProposal.creditAccountId()).isEqualTo(configuredClearing.id());
        assertThat(feeProposal.creditAccountId()).isNotEqualTo(unrelatedGstAsset.id());
    }

    @Test
    void escalatesToManualInvestigationWhenConfiguredClearingOrFeeAccountIsMissing() {
        AccountView unrelatedGstAsset = account("DEMO_GST_INPUT_CREDIT", AccountType.ASSET, "INR");
        AccountView unrelatedExpense = account("AA_MISC_EXPENSE", AccountType.EXPENSE, "INR");
        AccountView configuredClearing = account("DEMO_SETTLEMENT_CLEARING", AccountType.ASSET, "INR");
        AccountView configuredSuspense = account("SUSPENSE-CLEARING", AccountType.LIABILITY, "INR");

        // Missing DEMO_SETTLEMENT_CLEARING for MISSING_INTERNAL_ENTRY -> escalates instead of picking DEMO_GST_INPUT_CREDIT
        TriageProposalOutput missingClearingEscalation = modelClient.proposeResolution(
                missingBreak("INR", 15_000L),
                List.of(unrelatedGstAsset, configuredSuspense),
                null
        );
        assertThat(missingClearingEscalation.proposedAction()).isEqualTo(ProposedAction.ESCALATE_MANUAL_INVESTIGATION);
        assertThat(missingClearingEscalation.debitAccountId()).isNull();
        assertThat(missingClearingEscalation.creditAccountId()).isNull();
        assertThat(missingClearingEscalation.rationale()).contains("DEMO_SETTLEMENT_CLEARING");

        // Missing DEMO_GATEWAY_FEE_EXPENSE for AMOUNT_MISMATCH_BEYOND_TOLERANCE -> escalates instead of picking AA_MISC_EXPENSE
        TriageProposalOutput missingFeeEscalation = modelClient.proposeResolution(
                feeBreak("INR", -590L),
                List.of(unrelatedExpense, configuredClearing),
                null
        );
        assertThat(missingFeeEscalation.proposedAction()).isEqualTo(ProposedAction.ESCALATE_MANUAL_INVESTIGATION);
        assertThat(missingFeeEscalation.debitAccountId()).isNull();
        assertThat(missingFeeEscalation.creditAccountId()).isNull();
        assertThat(missingFeeEscalation.rationale()).contains("DEMO_GATEWAY_FEE_EXPENSE");
    }

    private static AccountView account(String code, AccountType type, String currency) {
        return new AccountView(UUID.randomUUID(), code, code, type, currency, 0L, false, Instant.now());
    }

    private static ReconciliationBreakView feeBreak(String currency, long variancePaise) {
        return new ReconciliationBreakView(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "RAZORPAY_SETTLEMENT",
                "EXT-FEE-1",
                24_410L,
                590L,
                currency,
                Instant.now(),
                "MDR + 18% GST short settlement",
                UUID.randomUUID(),
                BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE,
                variancePaise,
                BreakStatus.OPEN,
                Instant.now(),
                null
        );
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
