package com.ledgerguard.triage;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Public read projection of a persisted, guardrailed break-triage proposal.
 */
public record BreakTriageProposalView(
        UUID id,
        UUID breakId,
        ProposedAction proposedAction,
        UUID debitAccountId,
        UUID creditAccountId,
        long adjustmentAmountPaise,
        BigDecimal confidenceScore,
        String rationale,
        JsonNode evidenceJson,
        GuardrailStatus guardrailStatus,
        String guardrailNotes,
        String modelId,
        String promptVersion,
        int latencyMs,
        Instant createdAt
) {
}
