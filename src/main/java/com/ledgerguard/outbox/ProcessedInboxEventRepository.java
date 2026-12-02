package com.ledgerguard.outbox;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

interface ProcessedInboxEventRepository extends JpaRepository<ProcessedInboxEventEntity, UUID> {
}
