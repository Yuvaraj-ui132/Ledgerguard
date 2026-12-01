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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "settlement_items")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class SettlementItemEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "batch_id", nullable = false, updatable = false)
    private UUID batchId;

    @Column(name = "row_number", nullable = false, updatable = false)
    private int rowNumber;

    @Column(name = "external_reference", nullable = false, length = 128)
    private String externalReference;

    @Column(name = "settled_amount_paise", nullable = false)
    private long settledAmountPaise;

    @Column(name = "reported_fee_paise", nullable = false)
    private long reportedFeePaise;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "settled_at", nullable = false)
    private Instant settledAt;

    @Column(name = "raw_narration", nullable = false, columnDefinition = "text")
    private String rawNarration;

    @Enumerated(EnumType.STRING)
    @Column(name = "match_status", nullable = false, length = 32)
    private MatchStatus matchStatus;

    @Column(name = "matched_journal_entry_id")
    private UUID matchedJournalEntryId;

    @Column(name = "match_confidence", nullable = false, precision = 5, scale = 4)
    private BigDecimal matchConfidence;

    @Column(name = "match_notes", columnDefinition = "text")
    private String matchNotes;

    SettlementItemEntity(
            UUID batchId,
            int rowNumber,
            String externalReference,
            long settledAmountPaise,
            long reportedFeePaise,
            String currency,
            Instant settledAt,
            String rawNarration) {
        this.batchId = batchId;
        this.rowNumber = rowNumber;
        this.externalReference = externalReference;
        this.settledAmountPaise = settledAmountPaise;
        this.reportedFeePaise = reportedFeePaise;
        this.currency = currency;
        this.settledAt = settledAt;
        this.rawNarration = rawNarration;
        this.matchStatus = MatchStatus.UNMATCHED;
        this.matchConfidence = BigDecimal.ZERO.setScale(4);
    }
}
