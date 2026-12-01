package com.ledgerguard.audit;

import java.time.Instant;
import java.util.UUID;

/**
 * Public read projection of a hash-chained audit event.
 */
public record AuditChainEventView(
        long sequenceNumber,
        UUID id,
        String eventType,
        String aggregateType,
        UUID aggregateId,
        String actorId,
        String actorRole,
        String payloadSha256,
        String previousHash,
        String recordHash,
        Instant occurredAt
) {
}
