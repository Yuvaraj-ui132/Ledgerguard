package com.ledgerguard.reconciliation;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

interface SettlementItemRepository extends JpaRepository<SettlementItemEntity, UUID> {

    List<SettlementItemEntity> findByBatchIdOrderByRowNumberAsc(UUID batchId);

    List<SettlementItemEntity> findByIdIn(Collection<UUID> ids);

    @Query("SELECT DISTINCT s.matchedJournalEntryId FROM SettlementItemEntity s WHERE s.matchedJournalEntryId IS NOT NULL")
    Set<UUID> findAllClaimedJournalEntryIds();

    @Query("""
            SELECT DISTINCT LOWER(TRIM(s.externalReference))
            FROM SettlementItemEntity s
            WHERE s.matchStatus IN (
                com.ledgerguard.reconciliation.MatchStatus.MATCHED_EXACT,
                com.ledgerguard.reconciliation.MatchStatus.MATCHED_FEE_ADJUSTED,
                com.ledgerguard.reconciliation.MatchStatus.MATCHED_FUZZY_WINDOW
            )
            """)
    Set<String> findAllPreviouslyMatchedExternalReferences();
}
