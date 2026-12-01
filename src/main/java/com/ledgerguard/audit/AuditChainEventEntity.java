package com.ledgerguard.audit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "audit_chain_events")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class AuditChainEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "sequence_number", nullable = false, unique = true, updatable = false)
    private long sequenceNumber;

    @Column(name = "event_type", nullable = false, updatable = false, length = 64)
    private String eventType;

    @Column(name = "aggregate_type", nullable = false, updatable = false, length = 64)
    private String aggregateType;

    @Column(name = "aggregate_id", nullable = false, updatable = false)
    private UUID aggregateId;

    @Column(name = "actor_id", nullable = false, updatable = false, length = 100)
    private String actorId;

    @Column(name = "actor_role", nullable = false, updatable = false, length = 100)
    private String actorRole;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "payload_sha256", nullable = false, updatable = false, length = 64)
    private String payloadSha256;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "previous_hash", nullable = false, updatable = false, length = 64)
    private String previousHash;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "record_hash", nullable = false, updatable = false, length = 64)
    private String recordHash;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    AuditChainEventEntity(
            long sequenceNumber,
            String eventType,
            String aggregateType,
            UUID aggregateId,
            String actorId,
            String actorRole,
            String payloadSha256,
            String previousHash,
            String recordHash,
            Instant occurredAt) {
        this.sequenceNumber = sequenceNumber;
        this.eventType = eventType;
        this.aggregateType = aggregateType;
        this.aggregateId = aggregateId;
        this.actorId = actorId;
        this.actorRole = actorRole;
        this.payloadSha256 = payloadSha256;
        this.previousHash = previousHash;
        this.recordHash = recordHash;
        this.occurredAt = occurredAt;
    }
}
