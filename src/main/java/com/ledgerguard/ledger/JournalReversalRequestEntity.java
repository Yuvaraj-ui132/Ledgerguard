package com.ledgerguard.ledger;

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
@Table(name = "journal_reversal_requests")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class JournalReversalRequestEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "journal_entry_id", nullable = false, updatable = false)
    private UUID journalEntryId;

    @Column(name = "reason", nullable = false, columnDefinition = "text")
    private String reason;

    @Setter
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private ReversalRequestStatus status;

    @Column(name = "requested_by", nullable = false, updatable = false, length = 120)
    private String requestedBy;

    @Column(name = "requested_at", nullable = false, updatable = false)
    private Instant requestedAt;

    @Setter
    @Column(name = "approved_by", length = 120)
    private String approvedBy;

    @Setter
    @Column(name = "approved_at")
    private Instant approvedAt;

    @Setter
    @Column(name = "reversal_journal_id")
    private UUID reversalJournalId;

    JournalReversalRequestEntity(
            UUID journalEntryId,
            String reason,
            ReversalRequestStatus status,
            String requestedBy,
            Instant requestedAt) {
        this.journalEntryId = journalEntryId;
        this.reason = reason;
        this.status = status;
        this.requestedBy = requestedBy;
        this.requestedAt = requestedAt;
    }
}
