package com.ledgerguard.ledger;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

interface JournalPostingRepository extends JpaRepository<JournalPostingEntity, UUID> {

    List<JournalPostingEntity> findByJournalEntryIdIn(Collection<UUID> journalEntryIds);
}
