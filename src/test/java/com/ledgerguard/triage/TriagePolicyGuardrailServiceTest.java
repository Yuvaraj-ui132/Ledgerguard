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

class TriagePolicyGuardrailServiceTest {

    private final TriagePolicyGuardrailService service = new TriagePolicyGuardrailService();

    @Test
    void forcesEscalationAndBlocksWhenConfidenceBelowThreshold() {
        UUID debitId = UUID.randomUUID();
        UUID creditId = UUID.randomUUID();
        List<AccountView> accounts = List.of(
                account(debitId, AccountType.EXPENSE),
                account(creditId, AccountType.ASSET)
        );
        ReconciliationBreakView brk = sampleBreak(-50_000L);

        var result = service.evaluate(brk, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                debitId,
                creditId,
                50_000L,
                new BigDecimal("0.6900"),
                "Low confidence guess",
                List.of("PAY-1")
        ), accounts);

        assertThat(result.proposedAction()).isEqualTo(ProposedAction.ESCALATE_MANUAL_INVESTIGATION);
        assertThat(result.guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);
    }

    @Test
    void flagsHighValueProposalsForSeniorApproval() {
        UUID debitId = UUID.randomUUID();
        UUID creditId = UUID.randomUUID();
        List<AccountView> accounts = List.of(
                account(debitId, "DEMO_GATEWAY_FEE_EXPENSE", AccountType.EXPENSE),
                account(creditId, "DEMO_SETTLEMENT_CLEARING", AccountType.ASSET)
        );
        ReconciliationBreakView brk = sampleBreak(-600_000L);

        var result = service.evaluate(brk, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                debitId,
                creditId,
                600_000L,
                new BigDecimal("0.9500"),
                "Large fee adjustment",
                List.of("PAY-1")
        ), accounts);

        assertThat(result.guardrailStatus()).isEqualTo(GuardrailStatus.REQUIRES_SENIOR_APPROVAL);
    }

    @Test
    void blocksUnknownAccountReferences() {
        UUID existingId = UUID.randomUUID();
        UUID unknownId = UUID.randomUUID();
        List<AccountView> accounts = List.of(account(existingId, AccountType.ASSET));
        ReconciliationBreakView brk = sampleBreak(-50_000L);

        var result = service.evaluate(brk, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                unknownId,
                existingId,
                50_000L,
                new BigDecimal("0.9500"),
                "Hallucinated account UUID",
                List.of("PAY-1")
        ), accounts);

        assertThat(result.guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);
    }

    @Test
    void respectsConfiguredSeniorApprovalThresholdStrictlyAboveBoundary() {
        TriagePolicyGuardrailService customThresholdService = new TriagePolicyGuardrailService(100_000L);
        UUID debitId = UUID.randomUUID();
        UUID creditId = UUID.randomUUID();
        List<AccountView> accounts = List.of(
                account(debitId, "DEMO_GATEWAY_FEE_EXPENSE", AccountType.EXPENSE),
                account(creditId, "DEMO_SETTLEMENT_CLEARING", AccountType.ASSET)
        );
        ReconciliationBreakView brk = sampleBreak(-200_000L);

        var atThreshold = customThresholdService.evaluate(brk, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                debitId,
                creditId,
                100_000L,
                new BigDecimal("0.9500"),
                "Exactly at threshold stays PASSED",
                List.of("PAY-1")
        ), accounts);
        assertThat(atThreshold.guardrailStatus()).isEqualTo(GuardrailStatus.PASSED);

        var aboveThreshold = customThresholdService.evaluate(brk, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT,
                debitId,
                creditId,
                100_001L,
                new BigDecimal("0.9500"),
                "One paisa above configured threshold requires senior approval",
                List.of("PAY-1")
        ), accounts);
        assertThat(aboveThreshold.guardrailStatus()).isEqualTo(GuardrailStatus.REQUIRES_SENIOR_APPROVAL);
    }

    @Test
    void enforcesConfiguredAccountCodesBlocksSwappedOrWrongLegsBlocksBlankConfigAndBlocksWriteOffVariance() {
        UUID feeId = UUID.randomUUID();
        UUID clearingId = UUID.randomUUID();
        UUID suspenseId = UUID.randomUUID();
        UUID otherExpenseId = UUID.randomUUID();
        UUID otherAssetId = UUID.randomUUID();
        UUID otherLiabilityId = UUID.randomUUID();

        List<AccountView> accounts = List.of(
                account(feeId, "  demo_gateway_fee_expense ", AccountType.EXPENSE),
                account(clearingId, "DEMO_SETTLEMENT_CLEARING", AccountType.ASSET),
                account(suspenseId, "SUSPENSE-CLEARING", AccountType.LIABILITY),
                account(otherExpenseId, "OTHER_FEE_EXPENSE", AccountType.EXPENSE),
                account(otherAssetId, "DEMO_GST_INPUT_CREDIT", AccountType.ASSET),
                account(otherLiabilityId, "DEMO_MERCHANT_PAYABLE", AccountType.LIABILITY)
        );
        ReconciliationBreakView feeBreak = sampleBreak(-50_000L);
        ReconciliationBreakView missingBreak = sampleMissingBreak(50_000L);

        // POST_FEE_ADJUSTMENT: valid (case-insensitive / trimmed) passes
        var validFee = service.evaluate(feeBreak, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT, feeId, clearingId, 50_000L,
                new BigDecimal("0.9200"), "Valid configured fee -> clearing", List.of("PAY-1")
        ), accounts);
        assertThat(validFee.guardrailStatus()).isEqualTo(GuardrailStatus.PASSED);

        // POST_FEE_ADJUSTMENT: wrong debit, wrong credit, swapped -> BLOCKED_BY_GUARDRAIL
        assertThat(service.evaluate(feeBreak, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT, otherExpenseId, clearingId, 50_000L,
                new BigDecimal("0.9200"), "Wrong debit fee", List.of("PAY-1")
        ), accounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);

        assertThat(service.evaluate(feeBreak, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT, feeId, otherAssetId, 50_000L,
                new BigDecimal("0.9200"), "Wrong credit clearing", List.of("PAY-1")
        ), accounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);

        assertThat(service.evaluate(feeBreak, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT, clearingId, feeId, 50_000L,
                new BigDecimal("0.9200"), "Swapped debit and credit", List.of("PAY-1")
        ), accounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);

        // POST_UNMATCHED_SETTLEMENT_CREDIT: valid passes; wrong debit, wrong credit, swapped -> BLOCKED_BY_GUARDRAIL
        assertThat(service.evaluate(missingBreak, new TriageProposalOutput(
                ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT, clearingId, suspenseId, 50_000L,
                new BigDecimal("0.9200"), "Valid configured clearing -> suspense", List.of("PAY-2")
        ), accounts).guardrailStatus()).isEqualTo(GuardrailStatus.PASSED);

        assertThat(service.evaluate(missingBreak, new TriageProposalOutput(
                ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT, otherAssetId, suspenseId, 50_000L,
                new BigDecimal("0.9200"), "Wrong debit clearing", List.of("PAY-2")
        ), accounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);

        assertThat(service.evaluate(missingBreak, new TriageProposalOutput(
                ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT, clearingId, otherLiabilityId, 50_000L,
                new BigDecimal("0.9200"), "Wrong credit suspense", List.of("PAY-2")
        ), accounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);

        assertThat(service.evaluate(missingBreak, new TriageProposalOutput(
                ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT, suspenseId, clearingId, 50_000L,
                new BigDecimal("0.9200"), "Swapped clearing and suspense", List.of("PAY-2")
        ), accounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);

        // WRITE_OFF_VARIANCE: always BLOCKED_BY_GUARDRAIL even with configured accounts
        assertThat(service.evaluate(feeBreak, new TriageProposalOutput(
                ProposedAction.WRITE_OFF_VARIANCE, feeId, clearingId, 50_000L,
                new BigDecimal("0.9500"), "Attempt write-off variance", List.of("PAY-1")
        ), accounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);

        // Custom configured codes are honoured; default codes rejected when custom codes are active
        TriagePolicyGuardrailService customConfigured = new TriagePolicyGuardrailService(
                500_000L, " CUSTOM_SUSP ", "CUSTOM_CLR", "CUSTOM_FEE"
        );
        UUID customFeeId = UUID.randomUUID();
        UUID customClrId = UUID.randomUUID();
        UUID customSuspId = UUID.randomUUID();
        List<AccountView> customAccounts = List.of(
                account(customFeeId, "custom_fee", AccountType.EXPENSE),
                account(customClrId, "CUSTOM_CLR", AccountType.ASSET),
                account(customSuspId, "CUSTOM_SUSP", AccountType.LIABILITY),
                account(feeId, "DEMO_GATEWAY_FEE_EXPENSE", AccountType.EXPENSE),
                account(clearingId, "DEMO_SETTLEMENT_CLEARING", AccountType.ASSET)
        );
        assertThat(customConfigured.evaluate(feeBreak, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT, customFeeId, customClrId, 50_000L,
                new BigDecimal("0.9500"), "Custom fee/clearing", List.of("PAY-1")
        ), customAccounts).guardrailStatus()).isEqualTo(GuardrailStatus.PASSED);
        assertThat(customConfigured.evaluate(missingBreak, new TriageProposalOutput(
                ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT, customClrId, customSuspId, 50_000L,
                new BigDecimal("0.9500"), "Custom clearing/suspense", List.of("PAY-2")
        ), customAccounts).guardrailStatus()).isEqualTo(GuardrailStatus.PASSED);
        assertThat(customConfigured.evaluate(feeBreak, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT, feeId, clearingId, 50_000L,
                new BigDecimal("0.9500"), "Default codes rejected under custom config", List.of("PAY-1")
        ), customAccounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);

        // Blank configured code must block, never allow any account
        TriagePolicyGuardrailService blankConfig = new TriagePolicyGuardrailService(
                500_000L, "   ", "DEMO_SETTLEMENT_CLEARING", ""
        );
        UUID blankCodeAccountId = UUID.randomUUID();
        List<AccountView> blankCodeAccounts = List.of(
                account(blankCodeAccountId, "   ", AccountType.EXPENSE),
                account(feeId, "DEMO_GATEWAY_FEE_EXPENSE", AccountType.EXPENSE),
                account(clearingId, "DEMO_SETTLEMENT_CLEARING", AccountType.ASSET),
                account(suspenseId, "SUSPENSE-CLEARING", AccountType.LIABILITY)
        );
        assertThat(blankConfig.evaluate(feeBreak, new TriageProposalOutput(
                ProposedAction.POST_FEE_ADJUSTMENT, blankCodeAccountId, clearingId, 50_000L,
                new BigDecimal("0.9500"), "Blank fee account should never match blank config", List.of("PAY-1")
        ), blankCodeAccounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);
        assertThat(blankConfig.evaluate(missingBreak, new TriageProposalOutput(
                ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT, clearingId, suspenseId, 50_000L,
                new BigDecimal("0.9500"), "Blank suspense config blocks suspense credit", List.of("PAY-2")
        ), blankCodeAccounts).guardrailStatus()).isEqualTo(GuardrailStatus.BLOCKED_BY_GUARDRAIL);
    }

    private AccountView account(UUID id, AccountType type) {
        return account(id, "CODE-" + id.toString().substring(0, 4), type);
    }

    private AccountView account(UUID id, String code, AccountType type) {
        return new AccountView(id, code, "Name", type, "INR", 0L, false, Instant.now());
    }

    private ReconciliationBreakView sampleMissingBreak(long variancePaise) {
        return new ReconciliationBreakView(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "RAZORPAY_SETTLEMENT",
                "PAY-2",
                150_000L,
                0L,
                "INR",
                Instant.now(),
                "NEFT/PAY-2",
                null,
                BreakReason.MISSING_INTERNAL_ENTRY,
                variancePaise,
                BreakStatus.OPEN,
                Instant.now(),
                null
        );
    }

    private ReconciliationBreakView sampleBreak(long variancePaise) {
        return new ReconciliationBreakView(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "RAZORPAY_SETTLEMENT",
                "PAY-1",
                150_000L,
                0L,
                "INR",
                Instant.now(),
                "PG/PAY-1",
                UUID.randomUUID(),
                BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE,
                variancePaise,
                BreakStatus.OPEN,
                Instant.now(),
                null
        );
    }
}
