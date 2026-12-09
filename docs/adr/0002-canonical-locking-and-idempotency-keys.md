# ADR-0002: Canonical Ascending UUID Row Locking & SHA-256 Idempotency Keys

- **Status:** Accepted
- **Date:** 2026-12-09

## Context
Two failure modes break payment ledgers under production load:
1. **AB-BA Database Deadlocks:** Concurrent transfers between Account A -> B and Account B -> A acquire `SELECT ... FOR UPDATE` locks in opposite orders, causing PostgreSQL deadlock aborts and failed payments.
2. **Duplicate Postings & Mutated Retries:** Gateway webhooks and client retries on timeouts re-send `POST /api/v1/payments`, `POST /api/v1/journals`, or `POST /api/v1/journals/{journalId}/reverse`. Naive key deduplication either loses race conditions or silently returns stale responses when a caller mutates the payload under an existing `Idempotency-Key`.

## Decision
1. **Canonical Ascending UUID Lock Ordering:** Before mutating any account balance, `LedgerService.lockAndApplyPostings(...)` extracts distinct `accountId` UUIDs from all posting legs, sorts them in ascending `UUID` order (`sorted()`), and acquires `PESSIMISTIC_WRITE` locks in a single deterministic query (`AccountRepository.findAllByIdInOrderByIdAsc(...)`). Every concurrent transaction acquires locks in identical global order, structurally eliminating lock cycles.
2. **Canonical SHA-256 + `FOR UPDATE` Idempotency Store (`idempotency_keys`):** `IdempotentIngestionService.executeIdempotent(...)`:
   - Recursively sorts JSON object keys (`TreeMap`) into canonical JSON (`canonicalize(...)`) and hashes it via SHA-256 (`request_hash`).
   - Atomically inserts `idempotency_keys` via `INSERT ... ON CONFLICT DO NOTHING` (`insertIfAbsent(...)`) followed by `SELECT ... FOR UPDATE` (`findByKeyForUpdate(...)`) to serialize concurrent identical retries.
   - Compares `record.getRequestHash()` with the current SHA-256 digest: any payload mismatch throws `ConflictException` (`409 Conflict`), while a matching completed record replays the persisted `response_status` (`201 Created`) and `response_body` (`JSONB`) without re-executing `LedgerFacade`.

## Consequences
- **Positive:** **100/100** concurrent bidirectional threads succeed with zero deadlocks and zero paise drift (`ConcurrentDeadlockStressIT`); reordered JSON key formatting retries replay identically (`201`), while mutated payloads fail fast (`409 Conflict`).
- **Trade-offs:** Slightly serialized lock contention when multiple transactions hit the same hot clearing/merchant account; `idempotency_keys` grows linearly with write volume and requires periodic archival in long-running deployments.

## Code & Migration References
- `src/main/resources/db/migration/V1__init_double_entry_ledger.sql` (`idempotency_keys`)
- `src/main/java/com/ledgerguard/ledger/LedgerService.java` (`lockAndApplyPostings`), `AccountRepository.java` (`findAllByIdInOrderByIdAsc`)
- `src/main/java/com/ledgerguard/ingestion/IdempotentIngestionService.java`, `IdempotencyKeyRepository.java`, `IngestionController.java`
- `src/test/java/com/ledgerguard/ConcurrentDeadlockStressIT.java`, `IdempotencyAndOutboxIT.java`
