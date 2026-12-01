package com.ledgerguard.triage;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Structured output schema produced by the triage model before deterministic guardrail evaluation.
 */
public record TriageProposalOutput(
        ProposedAction proposedAction,
        UUID debitAccountId,
        UUID creditAccountId,
        long adjustmentAmountPaise,
        BigDecimal confidenceScore,
        String rationale,
        List<String> citedReferences
) {
}
