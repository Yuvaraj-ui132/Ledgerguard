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
                account(debitId, AccountType.EXPENSE),
                account(creditId, AccountType.ASSET)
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
                account(debitId, AccountType.EXPENSE),
                account(creditId, AccountType.ASSET)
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

    private AccountView account(UUID id, AccountType type) {
        return new AccountView(id, "CODE-" + id.toString().substring(0, 4), "Name", type, "INR", 0L, false, Instant.now());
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
