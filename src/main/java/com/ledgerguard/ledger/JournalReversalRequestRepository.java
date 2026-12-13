package com.ledgerguard.ledger;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

interface JournalReversalRequestRepository extends JpaRepository<JournalReversalRequestEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM JournalReversalRequestEntity r WHERE r.id = :id")
    Optional<JournalReversalRequestEntity> findByIdForUpdate(@Param("id") UUID id);

    boolean existsByJournalEntryIdAndStatus(UUID journalEntryId, ReversalRequestStatus status);

    Page<JournalReversalRequestEntity> findByStatus(ReversalRequestStatus status, Pageable pageable);
}
