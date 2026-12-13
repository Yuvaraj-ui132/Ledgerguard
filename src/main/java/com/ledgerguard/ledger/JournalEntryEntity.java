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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "journal_entries")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class JournalEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "reference_id", nullable = false, unique = true, length = 128)
    private String referenceId;

    @Column(name = "description", nullable = false, columnDefinition = "text")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_type", nullable = false, length = 20)
    private EntryType entryType;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Setter
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private JournalStatus status;

    @Column(name = "reversed_journal_id", unique = true)
    private UUID reversedJournalId;

    @Column(name = "reversal_reason", columnDefinition = "text")
    private String reversalReason;

    @Column(name = "created_by", nullable = false, length = 100)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Setter
    @Column(name = "reversed_by", length = 120)
    private String reversedBy;

    @Setter
    @Column(name = "reversal_approved_by", length = 120)
    private String reversalApprovedBy;

    JournalEntryEntity(
            String referenceId,
            String description,
            EntryType entryType,
            JournalStatus status,
            String createdBy,
            Instant createdAt) {
        this(referenceId, description, entryType, "INR", status, null, null, createdBy, createdAt);
    }

    JournalEntryEntity(
            String referenceId,
            String description,
            EntryType entryType,
            String currency,
            JournalStatus status,
            String createdBy,
            Instant createdAt) {
        this(referenceId, description, entryType, currency, status, null, null, createdBy, createdAt);
    }

    JournalEntryEntity(
            String referenceId,
            String description,
            EntryType entryType,
            String currency,
            JournalStatus status,
            UUID reversedJournalId,
            String reversalReason,
            String createdBy,
            Instant createdAt) {
        this.referenceId = referenceId;
        this.description = description;
        this.entryType = entryType;
        this.currency = currency;
        this.status = status;
        this.reversedJournalId = reversedJournalId;
        this.reversalReason = reversalReason;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
    }
}
