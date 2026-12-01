package com.ledgerguard.ledger;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface JournalEntryRepository extends JpaRepository<JournalEntryEntity, UUID> {

    boolean existsByReferenceId(String referenceId);

    Optional<JournalEntryEntity> findByReferenceIdIgnoreCase(String referenceId);

    List<JournalEntryEntity> findByEntryTypeAndStatusAndCreatedAtBetweenOrderByCreatedAtAsc(
            EntryType entryType,
            JournalStatus status,
            Instant fromInclusive,
            Instant toInclusive
    );
}
