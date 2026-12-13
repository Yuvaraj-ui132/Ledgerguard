package com.ledgerguard.approval;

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
import java.util.UUID;

interface AdjustmentApprovalRepository extends JpaRepository<AdjustmentApprovalEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM AdjustmentApprovalEntity a WHERE a.id = :id")
    Optional<AdjustmentApprovalEntity> findByIdForUpdate(@Param("id") UUID id);

    boolean existsByProposalId(UUID proposalId);

    boolean existsByBreakIdAndStatusIn(UUID breakId, Collection<ApprovalStatus> statuses);

    List<AdjustmentApprovalEntity> findByPostedJournalEntryIdAndStatus(
            UUID postedJournalEntryId,
            ApprovalStatus status);

    int countByBreakIdAndStatus(UUID breakId, ApprovalStatus status);

    @Query("""
            SELECT COUNT(a) > 0
            FROM AdjustmentApprovalEntity a
            WHERE a.breakId = :breakId
              AND a.id <> :excludeApprovalId
              AND a.status IN :statuses
            """)
    boolean existsOtherByBreakIdAndStatusIn(
            @Param("breakId") UUID breakId,
            @Param("excludeApprovalId") UUID excludeApprovalId,
            @Param("statuses") Collection<ApprovalStatus> statuses);

    List<AdjustmentApprovalEntity> findByStatusOrderByCreatedAtAsc(ApprovalStatus status);

    List<AdjustmentApprovalEntity> findAllByOrderByCreatedAtAsc();

    Page<AdjustmentApprovalEntity> findByStatus(ApprovalStatus status, Pageable pageable);
}
