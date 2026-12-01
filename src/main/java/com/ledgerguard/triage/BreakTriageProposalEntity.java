package com.ledgerguard.triage;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "break_triage_proposals")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class BreakTriageProposalEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "break_id", nullable = false, updatable = false)
    private UUID breakId;

    @Enumerated(EnumType.STRING)
    @Column(name = "proposed_action", nullable = false, length = 48)
    private ProposedAction proposedAction;

    @Column(name = "debit_account_id")
    private UUID debitAccountId;

    @Column(name = "credit_account_id")
    private UUID creditAccountId;

    @Column(name = "adjustment_amount_paise", nullable = false)
    private long adjustmentAmountPaise;

    @Column(name = "confidence_score", nullable = false, precision = 5, scale = 4)
    private BigDecimal confidenceScore;

    @Column(name = "rationale", nullable = false, columnDefinition = "text")
    private String rationale;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "evidence_json", nullable = false, columnDefinition = "jsonb")
    private JsonNode evidenceJson;

    @Enumerated(EnumType.STRING)
    @Column(name = "guardrail_status", nullable = false, length = 32)
    private GuardrailStatus guardrailStatus;

    @Column(name = "guardrail_notes", columnDefinition = "text")
    private String guardrailNotes;

    @Column(name = "model_id", nullable = false, length = 64)
    private String modelId;

    @Column(name = "prompt_version", nullable = false, length = 32)
    private String promptVersion;

    @Column(name = "latency_ms", nullable = false)
    private int latencyMs;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    BreakTriageProposalEntity(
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
            Instant createdAt) {
        this.breakId = breakId;
        this.proposedAction = proposedAction;
        this.debitAccountId = debitAccountId;
        this.creditAccountId = creditAccountId;
        this.adjustmentAmountPaise = adjustmentAmountPaise;
        this.confidenceScore = confidenceScore;
        this.rationale = rationale;
        this.evidenceJson = evidenceJson;
        this.guardrailStatus = guardrailStatus;
        this.guardrailNotes = guardrailNotes;
        this.modelId = modelId;
        this.promptVersion = promptVersion;
        this.latencyMs = latencyMs;
        this.createdAt = createdAt;
    }
}
