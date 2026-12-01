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

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "settlement_batches")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class SettlementBatchEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "batch_reference", nullable = false, unique = true, length = 128)
    private String batchReference;

    @Column(name = "source_provider", nullable = false, length = 64)
    private String sourceProvider;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "file_sha256", nullable = false, unique = true, length = 64)
    private String fileSha256;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private BatchStatus status;

    @Column(name = "total_rows", nullable = false)
    private int totalRows;

    @Column(name = "matched_exact_count", nullable = false)
    private int matchedExactCount;

    @Column(name = "matched_fee_adjusted_count", nullable = false)
    private int matchedFeeAdjustedCount;

    @Column(name = "matched_fuzzy_count", nullable = false)
    private int matchedFuzzyCount;

    @Column(name = "break_count", nullable = false)
    private int breakCount;

    @Column(name = "uploaded_by", nullable = false, length = 100)
    private String uploadedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    SettlementBatchEntity(
            String batchReference,
            String sourceProvider,
            String fileSha256,
            int totalRows,
            String uploadedBy,
            Instant createdAt) {
        this.batchReference = batchReference;
        this.sourceProvider = sourceProvider;
        this.fileSha256 = fileSha256;
        this.status = BatchStatus.PROCESSING;
        this.totalRows = totalRows;
        this.uploadedBy = uploadedBy;
        this.createdAt = createdAt;
    }
}
