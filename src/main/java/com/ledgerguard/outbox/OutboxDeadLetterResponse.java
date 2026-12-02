package com.ledgerguard.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * Response payload describing a dead-lettered or replayed outbox event.
 */
public record OutboxDeadLetterResponse(
        UUID id,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        String status,
        int retryCount,
        String lastError,
        Instant createdAt,
        Instant nextAttemptAt) {

    static OutboxDeadLetterResponse from(OutboxEventEntity entity) {
        return new OutboxDeadLetterResponse(
                entity.getId(),
                entity.getAggregateType(),
                entity.getAggregateId(),
                entity.getEventType(),
                entity.getStatus().name(),
                entity.getRetryCount(),
                entity.getLastError(),
                entity.getCreatedAt(),
                entity.getNextAttemptAt());
    }
}
