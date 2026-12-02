package com.ledgerguard.ledger;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface JournalEntryRepository extends JpaRepository<JournalEntryEntity, UUID> {

    boolean existsByReferenceId(String referenceId);

    boolean existsByReversedJournalId(UUID reversedJournalId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT j FROM JournalEntryEntity j WHERE j.id = :id")
    Optional<JournalEntryEntity> findByIdForUpdate(@Param("id") UUID id);

    Optional<JournalEntryEntity> findByReferenceIdIgnoreCase(String referenceId);

    List<JournalEntryEntity> findByEntryTypeAndStatusAndCreatedAtBetweenOrderByCreatedAtAsc(
            EntryType entryType,
            JournalStatus status,
            Instant fromInclusive,
            Instant toInclusive
    );
}
