package com.ledgerguard.reconciliation;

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
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "reconciliation_breaks")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class ReconciliationBreakEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "batch_id", nullable = false, updatable = false)
    private UUID batchId;

    @Column(name = "settlement_item_id", nullable = false, unique = true, updatable = false)
    private UUID settlementItemId;

    @Column(name = "candidate_journal_entry_id")
    private UUID candidateJournalEntryId;

    @Enumerated(EnumType.STRING)
    @Column(name = "break_reason", nullable = false, length = 48)
    private BreakReason breakReason;

    @Column(name = "variance_paise", nullable = false)
    private long variancePaise;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private BreakStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    ReconciliationBreakEntity(
            UUID batchId,
            UUID settlementItemId,
            UUID candidateJournalEntryId,
            BreakReason breakReason,
            long variancePaise,
            Instant createdAt) {
        this.batchId = batchId;
        this.settlementItemId = settlementItemId;
        this.candidateJournalEntryId = candidateJournalEntryId;
        this.breakReason = breakReason;
        this.variancePaise = variancePaise;
        this.status = BreakStatus.OPEN;
        this.createdAt = createdAt;
    }
}
