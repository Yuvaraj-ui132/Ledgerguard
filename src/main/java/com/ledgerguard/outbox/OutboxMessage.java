package com.ledgerguard.outbox;

import java.util.UUID;

/**
 * Domain event emitted by the outbox relay upon publishing an outbox record.
 */
public record OutboxMessage(
        UUID eventId,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        String payload
) {
}
