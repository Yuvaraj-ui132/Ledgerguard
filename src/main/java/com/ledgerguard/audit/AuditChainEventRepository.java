package com.ledgerguard.audit;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface AuditChainEventRepository extends JpaRepository<AuditChainEventEntity, UUID> {

    Optional<AuditChainEventEntity> findTopByOrderBySequenceNumberDesc();

    List<AuditChainEventEntity> findAllByOrderBySequenceNumberAsc();
}
