package com.ledgerguard.triage;

import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Deterministic policy engine evaluated after model output and before persisting proposals.
 */
@Component
class TriagePolicyGuardrailService {

    static final BigDecimal MIN_CONFIDENCE = new BigDecimal("0.7000");
    static final long HIGH_VALUE_THRESHOLD_PAISE = 500_000L; // ₹5,000.00

    private final long seniorApprovalThresholdPaise;
    private final String suspenseAccountCode;
    private final String clearingAccountCode;
    private final String feeAccountCode;

    TriagePolicyGuardrailService() {
        this(
                HIGH_VALUE_THRESHOLD_PAISE,
                DeterministicTriageModelClient.DEFAULT_SUSPENSE_ACCOUNT_CODE,
                DeterministicTriageModelClient.DEFAULT_CLEARING_ACCOUNT_CODE,
                DeterministicTriageModelClient.DEFAULT_FEE_ACCOUNT_CODE
        );
    }

    TriagePolicyGuardrailService(long seniorApprovalThresholdPaise) {
        this(
                seniorApprovalThresholdPaise,
                DeterministicTriageModelClient.DEFAULT_SUSPENSE_ACCOUNT_CODE,
                DeterministicTriageModelClient.DEFAULT_CLEARING_ACCOUNT_CODE,
                DeterministicTriageModelClient.DEFAULT_FEE_ACCOUNT_CODE
        );
    }

    @Autowired
    TriagePolicyGuardrailService(
            @Value("${ledgerguard.approval.senior-threshold-paise:" + HIGH_VALUE_THRESHOLD_PAISE + "}")
            long seniorApprovalThresholdPaise,
            @Value("${ledgerguard.triage.suspense-account-code:" + DeterministicTriageModelClient.DEFAULT_SUSPENSE_ACCOUNT_CODE + "}")
            String suspenseAccountCode,
            @Value("${ledgerguard.triage.clearing-account-code:" + DeterministicTriageModelClient.DEFAULT_CLEARING_ACCOUNT_CODE + "}")
            String clearingAccountCode,
            @Value("${ledgerguard.triage.fee-account-code:" + DeterministicTriageModelClient.DEFAULT_FEE_ACCOUNT_CODE + "}")
            String feeAccountCode) {
        if (seniorApprovalThresholdPaise <= 0) {
            throw new IllegalArgumentException(
                    "ledgerguard.approval.senior-threshold-paise must be positive: " + seniorApprovalThresholdPaise);
        }
        this.seniorApprovalThresholdPaise = seniorApprovalThresholdPaise;
        this.suspenseAccountCode = normalizeConfiguredCode(suspenseAccountCode);
        this.clearingAccountCode = normalizeConfiguredCode(clearingAccountCode);
        this.feeAccountCode = normalizeConfiguredCode(feeAccountCode);
    }

    EvaluationResult evaluate(
            ReconciliationBreakView breakView,
            TriageProposalOutput rawOutput,
            List<AccountView> activeAccounts) {
        if (rawOutput == null) {
            return new EvaluationResult(
                    ProposedAction.ESCALATE_MANUAL_INVESTIGATION,
                    null,
                    null,
                    0L,
                    BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP),
                    "Model returned empty triage proposal",
                    List.of(breakView.externalReference()),
                    GuardrailStatus.BLOCKED_BY_GUARDRAIL,
                    "Blocked: null model output"
            );
        }

        List<String> violations = new ArrayList<>();
        List<String> notices = new ArrayList<>();

        ProposedAction effectiveAction = rawOutput.proposedAction() != null
                ? rawOutput.proposedAction()
                : ProposedAction.ESCALATE_MANUAL_INVESTIGATION;

        BigDecimal confidence = rawOutput.confidenceScore() != null
                ? rawOutput.confidenceScore().setScale(4, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);

        if (confidence.compareTo(MIN_CONFIDENCE) < 0) {
            effectiveAction = ProposedAction.ESCALATE_MANUAL_INVESTIGATION;
            violations.add("Confidence score " + confidence + " below minimum threshold " + MIN_CONFIDENCE);
        }

        long amountPaise = Math.max(0L, rawOutput.adjustmentAmountPaise());
        UUID debitId = rawOutput.debitAccountId();
        UUID creditId = rawOutput.creditAccountId();

        if (effectiveAction.requiresJournalPosting()) {
            if (effectiveAction == ProposedAction.WRITE_OFF_VARIANCE) {
                violations.add("WRITE_OFF_VARIANCE proposals are blocked until dedicated write-off accounts are configured");
            }
            Map<UUID, AccountView> activeById = activeAccounts.stream()
                    .collect(Collectors.toMap(AccountView::id, Function.identity(), (a, b) -> a));

            if (amountPaise <= 0) {
                violations.add("Adjustment amountPaise must be strictly positive for posting actions");
            }
            if (debitId == null || creditId == null) {
                violations.add("Both debitAccountId and creditAccountId are required for posting actions");
            } else if (debitId.equals(creditId)) {
                violations.add("debitAccountId and creditAccountId must be distinct");
            } else if (!activeById.containsKey(debitId) || !activeById.containsKey(creditId)) {
                violations.add("Proposed debit or credit account does not exist in active chart of accounts");
            } else {
                String breakCurrency = normalizeCurrency(breakView.currency());
                AccountView debitAcct = activeById.get(debitId);
                AccountView creditAcct = activeById.get(creditId);
                if (!normalizeCurrency(debitAcct.currency()).equals(breakCurrency)
                        || !normalizeCurrency(creditAcct.currency()).equals(breakCurrency)) {
                    violations.add("Proposed account currencies must match break currency " + breakCurrency);
                }
                validateConfiguredPostingAccounts(effectiveAction, debitAcct, creditAcct, violations);
            }

            long maxAllowedVariance = Math.abs(breakView.variancePaise());
            if (amountPaise > maxAllowedVariance) {
                violations.add("Proposed adjustment " + amountPaise + " paise exceeds break variance cap "
                        + maxAllowedVariance + " paise");
            }

            if (amountPaise > seniorApprovalThresholdPaise) {
                notices.add("Amount " + amountPaise + " paise exceeds senior approval threshold "
                        + seniorApprovalThresholdPaise + " paise");
            }
            if (rawOutput.rationale() == null || rawOutput.rationale().isBlank()) {
                violations.add("Rationale must not be blank for journal posting proposals");
            }
        }

        GuardrailStatus status;
        String notes;
        if (!violations.isEmpty()) {
            status = GuardrailStatus.BLOCKED_BY_GUARDRAIL;
            notes = String.join("; ", violations);
        } else if (!notices.isEmpty()) {
            status = GuardrailStatus.REQUIRES_SENIOR_APPROVAL;
            notes = String.join("; ", notices);
        } else {
            status = GuardrailStatus.PASSED;
            notes = "All deterministic policy guardrails passed";
        }

        String rationale = (rawOutput.rationale() != null && !rawOutput.rationale().isBlank())
                ? rawOutput.rationale().trim()
                : "No rationale provided";
        List<String> citedRefs = rawOutput.citedReferences() != null ? rawOutput.citedReferences() : List.of();

        return new EvaluationResult(
                effectiveAction,
                debitId,
                creditId,
                amountPaise,
                confidence,
                rationale,
                citedRefs,
                status,
                notes
        );
    }

    private void validateConfiguredPostingAccounts(
            ProposedAction action,
            AccountView debitAcct,
            AccountView creditAcct,
            List<String> violations) {
        switch (action) {
            case POST_FEE_ADJUSTMENT -> {
                requireAccountMatchesConfigured(action, "debit", debitAcct, feeAccountCode, "fee", violations);
                requireAccountMatchesConfigured(action, "credit", creditAcct, clearingAccountCode, "clearing", violations);
            }
            case POST_UNMATCHED_SETTLEMENT_CREDIT -> {
                requireAccountMatchesConfigured(action, "debit", debitAcct, clearingAccountCode, "clearing", violations);
                requireAccountMatchesConfigured(action, "credit", creditAcct, suspenseAccountCode, "suspense", violations);
            }
            case WRITE_OFF_VARIANCE, ESCALATE_MANUAL_INVESTIGATION -> {
                // WRITE_OFF_VARIANCE is already blocked above; escalation requires no posting accounts
            }
        }
    }

    private static void requireAccountMatchesConfigured(
            ProposedAction action,
            String leg,
            AccountView account,
            String configuredCode,
            String roleName,
            List<String> violations) {
        if (configuredCode.isBlank()) {
            violations.add("Configured triage " + roleName + " account code is blank; cannot approve " + action);
            return;
        }
        String accountCode = normalizeConfiguredCode(account.code());
        if (!accountCode.equalsIgnoreCase(configuredCode)) {
            violations.add(action + " " + leg + " account code '" + (accountCode.isEmpty() ? "<blank>" : accountCode)
                    + "' does not match configured " + roleName + " account code '" + configuredCode + "'");
        }
    }

    private static String normalizeConfiguredCode(String code) {
        return (code != null && !code.isBlank()) ? code.trim().toUpperCase(Locale.ROOT) : "";
    }

    private static String normalizeCurrency(String rawCurrency) {
        return (rawCurrency == null || rawCurrency.isBlank())
                ? "INR"
                : rawCurrency.trim().toUpperCase(Locale.ROOT);
    }

    record EvaluationResult(
            ProposedAction proposedAction,
            UUID debitAccountId,
            UUID creditAccountId,
            long adjustmentAmountPaise,
            BigDecimal confidenceScore,
            String rationale,
            List<String> citedReferences,
            GuardrailStatus guardrailStatus,
            String guardrailNotes
    ) {
    }
}
