# LedgerGuard Architecture Decision Records (ADRs)

This directory captures the core architectural decisions behind **LedgerGuard**, documenting the invariants, concurrency controls, reliability patterns, AI safety boundaries, and tamper-evident audit guarantees enforced across the Spring Modulith application and PostgreSQL 16 (`pgvector`) engine.

## ADR Format

Every ADR follows a consistent structure:
- **Status:** Lifecycle state (`Accepted`, `Superseded`, `Deprecated`).
- **Date:** Decision date (`YYYY-MM-DD`).
- **Context:** Operational or failure-mode problem requiring a structural trade-off.
- **Decision:** Exact mechanism adopted at the JVM and database/broker boundaries.
- **Consequences:** Positive guarantees and explicit operational trade-offs.
- **Code & Migration References:** Exact codebase classes, Flyway SQL migrations, tables, triggers, and verification suites.

## Decision Log

| ADR | Title | Status | Core Mechanism |
| :--- | :--- | :--- | :--- |
| [ADR-0001](0001-integer-paise-and-db-balance-trigger.md) | Integer Paise Representation & Deferred PostgreSQL Balance Trigger | Accepted | `BIGINT` paise + `trg_enforce_journal_entry_balance` (`V1`, `V2`, `V6`, `V8`) |
| [ADR-0002](0002-canonical-locking-and-idempotency-keys.md) | Canonical Ascending UUID Row Locking & SHA-256 Idempotency Keys | Accepted | Sorted `PESSIMISTIC_WRITE` locks + `idempotency_keys` (`IdempotentIngestionService`) |
| [ADR-0003](0003-transactional-outbox-skip-locked-and-dlq.md) | Transactional Outbox with `SKIP LOCKED` Relay & Admin DLQ Replay | Accepted | `Propagation.MANDATORY` + `outbox_events` + Kafka `processed_inbox_events` (`V1`, `V7`) |
| [ADR-0004](0004-pgvector-rag-with-deterministic-guardrails.md) | `pgvector` HNSW Break RAG with Deterministic Policy Guardrails | Accepted | `vector(64)` cosine memory (`V9`) + `PiiRedactor` + `TriagePolicyGuardrailService` |
| [ADR-0005](0005-four-eyes-maker-checker-and-sha256-audit-chain.md) | Four-Eyes Maker-Checker Enforcement & Keyed HMAC-SHA256 Audit Chain | Accepted | JWT `sub` anti-spoofing + `audit_chain_events` immutability triggers (`V4`, `V5`, `V11`, `V16`) |
