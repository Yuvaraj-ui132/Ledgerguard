package com.ledgerguard.reconciliation;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

interface SettlementBatchRepository extends JpaRepository<SettlementBatchEntity, UUID> {

    boolean existsByFileSha256(String fileSha256);

    boolean existsByBatchReference(String batchReference);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE SettlementBatchEntity b
            SET b.matchedExactCount = CASE
                    WHEN b.matchedExactCount >= :exactDecrement THEN b.matchedExactCount - :exactDecrement
                    ELSE 0
                END,
                b.matchedFeeAdjustedCount = CASE
                    WHEN b.matchedFeeAdjustedCount >= :feeDecrement THEN b.matchedFeeAdjustedCount - :feeDecrement
                    ELSE 0
                END,
                b.matchedFuzzyCount = CASE
                    WHEN b.matchedFuzzyCount >= :fuzzyDecrement THEN b.matchedFuzzyCount - :fuzzyDecrement
                    ELSE 0
                END,
                b.breakCount = b.breakCount + :breakIncrement
            WHERE b.id = :batchId
            """)
    int applyReopenCounters(
            @Param("batchId") UUID batchId,
            @Param("exactDecrement") int exactDecrement,
            @Param("feeDecrement") int feeDecrement,
            @Param("fuzzyDecrement") int fuzzyDecrement,
            @Param("breakIncrement") int breakIncrement);
}
