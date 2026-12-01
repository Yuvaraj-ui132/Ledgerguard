package com.ledgerguard.reconciliation;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface SettlementBatchRepository extends JpaRepository<SettlementBatchEntity, UUID> {

    boolean existsByFileSha256(String fileSha256);

    boolean existsByBatchReference(String batchReference);
}
