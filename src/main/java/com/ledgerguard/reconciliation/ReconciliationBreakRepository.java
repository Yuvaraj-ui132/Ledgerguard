package com.ledgerguard.reconciliation;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

interface ReconciliationBreakRepository extends JpaRepository<ReconciliationBreakEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM ReconciliationBreakEntity b WHERE b.id = :id")
    Optional<ReconciliationBreakEntity> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            SELECT DISTINCT CONCAT(
                CASE LOWER(TRIM(sb.sourceProvider))
                    WHEN 'razorpay_settlement' THEN 'razorpay'
                    WHEN 'stripe_us' THEN 'stripe'
                    WHEN 'cashfree_settlement' THEN 'cashfree'
                    WHEN 'hdfc_nodal' THEN 'hdfc'
                    WHEN 'hdfc_bank_statement' THEN 'hdfc'
                    WHEN 'hdfc_cms' THEN 'hdfc'
                    ELSE LOWER(TRIM(sb.sourceProvider))
                END,
                '|',
                LOWER(TRIM(si.externalReference))
            )
            FROM ReconciliationBreakEntity b
            JOIN SettlementBatchEntity sb ON b.batchId = sb.id
            JOIN SettlementItemEntity si ON b.settlementItemId = si.id
            WHERE b.status IN :statuses
            """)
    Set<String> findProviderReferenceKeysByBreakStatusIn(@Param("statuses") Collection<BreakStatus> statuses);

    @Query("""
            SELECT COUNT(b) > 0
            FROM ReconciliationBreakEntity b
            JOIN SettlementBatchEntity sb ON b.batchId = sb.id
            JOIN SettlementItemEntity si ON b.settlementItemId = si.id
            WHERE (
                CASE LOWER(TRIM(sb.sourceProvider))
                    WHEN 'razorpay_settlement' THEN 'razorpay'
                    WHEN 'stripe_us' THEN 'stripe'
                    WHEN 'cashfree_settlement' THEN 'cashfree'
                    WHEN 'hdfc_nodal' THEN 'hdfc'
                    WHEN 'hdfc_bank_statement' THEN 'hdfc'
                    WHEN 'hdfc_cms' THEN 'hdfc'
                    ELSE LOWER(TRIM(sb.sourceProvider))
                END
            ) = (
                CASE LOWER(TRIM(:sourceProvider))
                    WHEN 'razorpay_settlement' THEN 'razorpay'
                    WHEN 'stripe_us' THEN 'stripe'
                    WHEN 'cashfree_settlement' THEN 'cashfree'
                    WHEN 'hdfc_nodal' THEN 'hdfc'
                    WHEN 'hdfc_bank_statement' THEN 'hdfc'
                    WHEN 'hdfc_cms' THEN 'hdfc'
                    ELSE LOWER(TRIM(:sourceProvider))
                END
            )
              AND LOWER(TRIM(si.externalReference)) = LOWER(TRIM(:externalReference))
              AND b.status IN :statuses
              AND b.id <> :excludeBreakId
            """)
    boolean existsSiblingBreakForProviderReferenceInStatus(
            @Param("sourceProvider") String sourceProvider,
            @Param("externalReference") String externalReference,
            @Param("statuses") Collection<BreakStatus> statuses,
            @Param("excludeBreakId") UUID excludeBreakId);

    List<ReconciliationBreakEntity> findByBatchIdOrderByCreatedAtAsc(UUID batchId);

    List<ReconciliationBreakEntity> findByStatusOrderByCreatedAtAsc(BreakStatus status);

    List<ReconciliationBreakEntity> findAllByOrderByCreatedAtAsc();

    Page<ReconciliationBreakEntity> findByBatchIdAndStatus(UUID batchId, BreakStatus status, Pageable pageable);

    Page<ReconciliationBreakEntity> findByBatchId(UUID batchId, Pageable pageable);

    Page<ReconciliationBreakEntity> findByStatus(BreakStatus status, Pageable pageable);

    Optional<ReconciliationBreakEntity> findBySettlementItemId(UUID settlementItemId);
}
