package com.ledgerguard.reconciliation;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface ReconciliationBreakRepository extends JpaRepository<ReconciliationBreakEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM ReconciliationBreakEntity b WHERE b.id = :id")
    Optional<ReconciliationBreakEntity> findByIdForUpdate(@Param("id") UUID id);

    List<ReconciliationBreakEntity> findByBatchIdOrderByCreatedAtAsc(UUID batchId);

    List<ReconciliationBreakEntity> findByStatusOrderByCreatedAtAsc(BreakStatus status);

    List<ReconciliationBreakEntity> findAllByOrderByCreatedAtAsc();
}
