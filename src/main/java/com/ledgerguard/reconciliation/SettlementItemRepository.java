package com.ledgerguard.reconciliation;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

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

    @Query("""
            SELECT COUNT(s) > 0
            FROM SettlementItemEntity s
            JOIN SettlementBatchEntity sb ON s.batchId = sb.id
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
              AND LOWER(TRIM(s.externalReference)) = LOWER(TRIM(:externalReference))
              AND s.matchStatus IN (
                  com.ledgerguard.reconciliation.MatchStatus.MATCHED_EXACT,
                  com.ledgerguard.reconciliation.MatchStatus.MATCHED_FEE_ADJUSTED,
                  com.ledgerguard.reconciliation.MatchStatus.MATCHED_FUZZY_WINDOW
              )
            """)
    boolean existsMatchedSettlementForProviderReference(
            @Param("sourceProvider") String sourceProvider,
            @Param("externalReference") String externalReference);

    @Query("""
            SELECT s
            FROM SettlementItemEntity s
            WHERE s.matchStatus IN (
                com.ledgerguard.reconciliation.MatchStatus.MATCHED_EXACT,
                com.ledgerguard.reconciliation.MatchStatus.MATCHED_FEE_ADJUSTED,
                com.ledgerguard.reconciliation.MatchStatus.MATCHED_FUZZY_WINDOW
            )
              AND (
                s.matchedJournalEntryId = :journalId
                OR (:referenceId IS NOT NULL AND LOWER(TRIM(s.externalReference)) = LOWER(TRIM(:referenceId)))
              )
            """)
    List<SettlementItemEntity> findMatchedItemsForReversedJournal(
            @Param("journalId") UUID journalId,
            @Param("referenceId") String referenceId);
}
