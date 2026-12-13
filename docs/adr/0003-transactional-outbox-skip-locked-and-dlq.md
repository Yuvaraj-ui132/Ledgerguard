# ADR-0003: Transactional Outbox with `SKIP LOCKED` Relay & Admin DLQ Replay

- **Status:** Accepted
- **Date:** 2026-12-09

## Context
Publishing domain events directly to Apache Kafka inside HTTP request transactions creates dual-write anomalies: if the database commits and Kafka fails (or vice versa), downstream consumers either miss ledger postings permanently or receive phantom events for rolled-back transactions. Additionally, a single malformed ("poison-pill") payload must not stall healthy events on the partition or relay loop.

## Decision
1. **Atomic Database Outbox (`Propagation.MANDATORY`):** `TransactionalOutboxService.enqueue(...)` mandates an active transaction and writes domain events (`JournalEntryPosted`, `JournalEntryReversed`, `ReconciliationBatchCompleted`, `BreakAdjustmentApproved`) to `outbox_events` (`status = 'PENDING'`) inside the exact same PostgreSQL commit as the ledger mutation.
2. **Concurrent-Safe `FOR UPDATE SKIP LOCKED` Relay Worker (`OutboxRelayWorker` + `OutboxRelayScheduler`):** `OutboxRelayScheduler` (`@EnableScheduling`, conditional on `ledgerguard.outbox.enabled=true` and `ledgerguard.outbox.scheduling-enabled=true`) invokes `OutboxRelayWorker.relayPendingEvents()` (`fixedDelayString = "${ledgerguard.outbox.poll-ms:500}"`), polling due `PENDING` rows (indexed via partial index `idx_outbox_events_pending_relay` on `next_attempt_at WHERE status = 'PENDING'`) using PostgreSQL `FOR UPDATE SKIP LOCKED`: relays skip rows locked by another relay; delivery is at-least-once and the inbox consumer deduplicates.
3. **Bounded Exponential Backoff & Poison-Pill `DEAD_LETTER` Queue:** Transient transport errors increment `retry_count`, record NUL-sanitized root diagnostics in `last_error` (`V7`), and schedule `next_attempt_at = now + 2^attempts` seconds. Events reaching `MAX_ATTEMPTS = 5` (including null/invalid payloads) transition cleanly to `DEAD_LETTER` without blocking healthy events in the same batch.
4. **Audited `ADMIN` Replay & Idempotent Kafka Consumer:** `OutboxDeadLetterService.replayDeadLetter(...)` (`POST /api/v1/outbox/dead-letters/{eventId}/replay`, `ADMIN` role only; `409 Conflict` for non-`DEAD_LETTER` rows) resets `status = PENDING`, `retry_count = 0`, clears `last_error`, and records `OUTBOX_DEAD_LETTER_REPLAYED` in the audit chain. `DomainEventInboxConsumer` quarantines poison envelopes and deduplicates redeliveries via `processed_inbox_events` (`event_id` PK, `V7`).

## Consequences
- **Positive:** Zero dual-write inconsistency; at-least-once broker delivery + idempotent inbox deduplication; poison-pill isolation keeps broker and relay partitions moving while preserving operator recovery via audited `ADMIN` replay.
- **Trade-offs:** Sub-second (`poll-ms: 500`) eventual delivery latency compared to synchronous publish; requires monitoring `ledgerguard.outbox.dlq.replays` and `DEAD_LETTER` queue depth.

## Code & Migration References
- `src/main/resources/db/migration/V1__init_double_entry_ledger.sql` (`outbox_events`, `idx_outbox_events_pending_relay`)
- `src/main/resources/db/migration/V7__init_processed_inbox_events.sql` (`processed_inbox_events`, `outbox_events.last_error`)
- `src/main/java/com/ledgerguard/outbox/TransactionalOutboxService.java`, `OutboxRelayScheduler.java`, `OutboxRelayWorker.java`, `OutboxEventRepository.java`, `OutboxDeadLetterService.java`, `OutboxController.java`, `DomainEventInboxConsumer.java`, `KafkaOutboxTransport.java`, `InMemoryOutboxTransport.java`
- `src/test/java/com/ledgerguard/KafkaOutboxEndToEndIT.java`
