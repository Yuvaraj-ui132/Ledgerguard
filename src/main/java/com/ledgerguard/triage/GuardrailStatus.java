package com.ledgerguard.triage;

/**
 * Deterministic policy evaluation outcome for an AI break-triage proposal.
 */
public enum GuardrailStatus {
    PASSED,
    REQUIRES_SENIOR_APPROVAL,
    BLOCKED_BY_GUARDRAIL
}
