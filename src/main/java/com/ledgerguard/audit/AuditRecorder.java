package com.ledgerguard.audit;

import java.util.UUID;

/**
 * Public transactional contract for appending tamper-evident hash-chained audit records.
 */
public interface AuditRecorder {

    /**
     * Appends an immutable hash-chained audit event within the caller's active transaction.
     */
    void recordEvent(String eventType, String aggregateType, UUID aggregateId, Object payload);
}
