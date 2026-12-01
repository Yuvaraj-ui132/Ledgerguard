package com.ledgerguard.outbox;

import java.util.UUID;

/**
 * Public outbox contract for atomically enqueuing domain events inside an active transaction.
 */
public interface OutboxPublisher {

    /**
     * Persists an outbox event within the caller's active transaction boundary.
     */
    void enqueue(String aggregateType, UUID aggregateId, String eventType, Object payload);
}
