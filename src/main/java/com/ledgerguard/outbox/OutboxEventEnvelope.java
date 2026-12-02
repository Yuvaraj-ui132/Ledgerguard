package com.ledgerguard.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * Canonical envelope published by the transactional outbox relay to downstream transports.
 */
public record OutboxEventEnvelope(
        UUID eventId,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        Instant occurredAt,
        String payload) {
}
