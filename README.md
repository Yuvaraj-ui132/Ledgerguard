# LedgerGuard

[![LedgerGuard CI](https://github.com/Yuvaraj-ui132/Ledgerguard/actions/workflows/ci.yml/badge.svg)](https://github.com/Yuvaraj-ui132/Ledgerguard/actions/workflows/ci.yml)

**LedgerGuard** is a double-entry payment ledger, 3-pass settlement reconciliation engine, guardrailed Spring AI + `pgvector` RAG break-triage copilot, and tamper-evident audit system built as a **Spring Modulith** modular monolith on **Java 21**, **Spring Boot 3.4.13**, **Apache Kafka**, and **PostgreSQL 16 (`pgvector`)**.

---

## Project Overview & Problem Statement

In high-volume payment processors and GCC fintech platforms, financial integrity breaks down across four common failure modes:
1. **Floating-point rounding drift & silent partial writes** in mutable balance columns.
2. **Database deadlocks and duplicate postings** under concurrent bidirectional transfers or retried webhooks.
3. **Unreconciled bank/gateway settlements** where MDR + GST deductions, T+1 settlement drift, and cryptic bank narrations create manual ops backlogs.
4. **Unconstrained LLM automation & insider tampering** where AI proposals or compromised operators can mutate ledger balances or rewrite audit history.

LedgerGuard solves these at both the **application boundary** and the **PostgreSQL engine level**: every monetary movement is an integer-paise, zero-sum double-entry journal verified by a deferred PostgreSQL `CONSTRAINT TRIGGER`, AI triage proposals are read-only and gated by deterministic Java policy guardrails + Four-Eyes Maker-Checker sign-off, and every state mutation is sealed in an append-only SHA-256 hash chain.

---

## Documentation & Engineering Deep Dives

- **[`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)** — Spring Modulith 8-module dependency graph, Flyway `V1`–`V9` ownership matrix, and Mermaid lifecycle sequence diagrams.
- **[`docs/adr/README.md`](docs/adr/README.md)** — 5 Architecture Decision Records (`ADR-0001` through `ADR-0005`) covering `BIGINT` paise + DB triggers, canonical locking + `Idempotency-Key`, `SKIP LOCKED` transactional outbox + DLQ, `pgvector` RAG + deterministic guardrails, and Four-Eyes Maker-Checker + SHA-256 hash chain.
- **[`docs/DEMO_RUNBOOK.md`](docs/DEMO_RUNBOOK.md)** — 5-minute timed walkthrough of the Ops & Audit Command Center UI and REST APIs.
- **[`docs/AI_EVAL_SCORECARD.md`](docs/AI_EVAL_SCORECARD.md)** & **[`docs/FREE_TIER_DEPLOYMENT.md`](docs/FREE_TIER_DEPLOYMENT.md)** — 25-case AI guardrail evaluation scorecard and `$0/month` Render + Neon + Upstash deployment runbook.

---

## Architecture & Spring Modulith Module Map

All domain modules enforce strict encapsulation under `com.ledgerguard` (JPA entities and repositories are package-private; cross-module calls go solely through public facades/SPIs), verified by `ApplicationModules.of(LedgerGuardApplication.class).verify()`.

```text
                    +-------------------------------------------+
                    |               ingestion                   |
                    |  Idempotent REST API & SHA-256 Key Locks  |
                    +-----+-------------------------------+-----+
                          |                               |
                          v                               v
+------------------+    +-------------------+    +-------------------+
|  reconciliation  +--->|      ledger       +--->|      outbox       |
| 3-Pass CSV/JSON  |    | Double-Entry Core |    | SKIP LOCKED Relay |
|  Matching Engine |    | & UUID Row Locks  |    +-------------------+
+--------+---------+    +---------+---------+              ^
         ^                        |                        |
         |                        +------------------------+
         |                        | (AuditRecorder / TrialBalanceProvider)
+--------+---------+              v
|      triage      |    +-------------------+
| Spring AI + Tool +--->|       audit       |
| Guardrails + RAG |    | SHA-256 Hash Chain|
+--------+---------+    +-------------------+
         ^                        ^
         | (BreakMemoryRecorder)  |
+--------+------------------------+---------+
|                 approval                  |
|   Maker-Checker & Four-Eyes Enforcement   |
+-------------------------------------------+

  [shared (OPEN)] -> JWT HS256 RBAC, RFC 7807 ProblemDetail, AuditHelper
```

| Module | Visibility & Role | Flyway Migrations |
| :--- | :--- | :--- |
| `shared` | `OPEN` kernel: HMAC-SHA256 JWT filter, RBAC `SecurityFilterChain`, `CorrelationIdFilter`, unified RFC 9457 `GlobalExceptionHandler`, `AuditHelper` | — |
| `ledger` | Chart of accounts, immutable `POSTED` & `REVERSAL` contra-entry journals, canonical UUID locking, overdraft guard, `TrialBalanceProvider` | `V1`, `V2`, `V6`, `V8` |
| `ingestion` | Idempotent `/api/v1/accounts`, `/journals`, `/journals/{id}/reverse`, `/payments` with SHA-256 canonical hashing + `FOR UPDATE` key locking | `V1` |
| `outbox` | `Propagation.MANDATORY` outbox enqueue, `FOR UPDATE SKIP LOCKED` relay (`InMemoryOutboxTransport` / `KafkaOutboxTransport`), idempotent Kafka inbox consumer & Admin DLQ replay API | `V1`, `V7` |
| `reconciliation` | CSV/JSON batch ingestion (`file_sha256` dedup), 3-pass matching engine, deterministic break classification | `V3` |
| `triage` | PII redaction, `pgvector` HNSW break memory (`resolved_break_memories`), read-only `@Tool` + `findSimilarResolvedBreaks` RAG retrieval, Spring AI / offline fallback, 5 guardrails | `V4`, `V9` |
| `approval` | Maker submission, Checker decision, Four-Eyes segregation of duties, atomic `ADJUSTMENT` posting, approved precedent ingestion | `V4` |
| `audit` | Append-only SHA-256 hash-chained `audit_chain_events`, chain integrity walk, real-time trial-balance summary | `V5` |

### Flyway Migration Inventory (`V1`–`V9`)
- `V1`: Core double-entry `accounts`, `journal_entries`, `journal_postings` (+ deferred zero-sum constraint trigger), `idempotency_keys`, `outbox_events`
- `V2`: `allow_overdraft` flag on `accounts`
- `V3`: `settlement_batches`, `settlement_items`, `reconciliation_breaks`
- `V4`: `break_triage_proposals`, `adjustment_approvals`
- `V5`: `audit_chain_events` (+ PostgreSQL immutability trigger preventing `UPDATE`/`DELETE`)
- `V6`: `reversed_journal_id` self-referential unique link for contra-entry `REVERSAL` journals
- `V7`: `processed_inbox_events` consumer deduplication table and `outbox_events.last_error`
- `V8`: Explicit `reversal_reason` audit column on `journal_entries`
- `V9`: `CREATE EXTENSION IF NOT EXISTS vector`, `resolved_break_memories` (`vector(64)`), and HNSW cosine index `idx_resolved_break_memories_embedding`

---

## Key Engineering Invariants & Security Controls

### 1. Double-Entry Zero-Sum Invariant & Overdraft Guard (`V1`, `V2`)
- **Integer Paise Representation:** All monetary amounts are stored as `BIGINT` paise (`amount_paise > 0`), eliminating floating-point rounding error.
- **PostgreSQL Deferred Constraint Trigger (`V1`):** `trg_enforce_journal_entry_balance` (`DEFERRABLE INITIALLY DEFERRED` on `journal_postings`) executes at `COMMIT` and rejects any transaction with `< 2` postings or `SUM(DEBIT) <> SUM(CREDIT)`.
- **Debit/Credit Normal Semantics & Overdraft Guard (`V2`):** `ASSET`/`EXPENSE` accounts increase on `DEBIT`; `LIABILITY`/`REVENUE`/`CLEARING` increase on `CREDIT`. `ASSET` accounts reject negative balances (`422 Unprocessable Entity`) unless `allow_overdraft = true`.

### 2. Deadlock-Free Concurrency via Canonical Lock Ordering
- Before updating balances, `LedgerService.postJournalEntry` extracts all `accountId`s, sorts them in **ascending UUID order**, and acquires `PESSIMISTIC_WRITE` row locks in one deterministic query (`ORDER BY a.id ASC`).
- Concurrent `audit_chain_events` appends serialize cleanly at transaction tail using PostgreSQL's `pg_advisory_xact_lock(hashtext('ledgerguard_audit_chain'))` with zero circular lock waits.

### 3. Idempotent Ingestion, Immutable Contra-Entry Reversals & Kafka Outbox (`V1`, `V6`, `V7`, `V8`)
- **Idempotent Ingestion:** `POST /api/v1/journals`, `POST /api/v1/journals/{journalId}/reverse`, and `POST /api/v1/payments` require an `Idempotency-Key` header, canonicalize the request JSON to a SHA-256 hex digest, and execute PostgreSQL `INSERT ... ON CONFLICT DO NOTHING` followed by `SELECT ... FOR UPDATE` (`201` exact replay on matching hash, `409 Conflict` on payload mutation).
- **Immutable Contra-Entry Reversals (`V6`, `V8`):** `LedgerFacade.reverseJournal` posts a new `REVERSAL` journal (`reversed_journal_id` linked to the original and explicit `reversal_reason` persisted and exposed on `JournalEntryResponse`) flipping every leg's `DEBIT`/`CREDIT` under canonical ascending UUID locks—never mutating `POSTED` rows. Duplicate reversals or reversing a `REVERSAL` return `409 Conflict`; conflicting `reason` on direct replay returns `409 Conflict`; asset overdrafts return `422 Unprocessable Entity`.
- **Transactional Outbox & Kafka Relay (`V7`):** Domain events (`JournalEntryPosted`, `JournalEntryReversed`, `ReconciliationBatchCompleted`, `BreakAdjustmentApproved`) are written to `outbox_events` inside the caller's `@Transactional` boundary (`Propagation.MANDATORY`) and polled in batches of 50 with `FOR UPDATE SKIP LOCKED`. `OutboxTransport` switches cleanly between `InMemoryOutboxTransport` (default) and `KafkaOutboxTransport` (`ledgerguard.outbox.kafka-enabled=true`, `acks=all`, partitioned by `aggregateId` with `eventId` fallback).
- **Idempotent Consumer, Poison-Pill Isolation & Admin DLQ Replay:**
  ```text
  outbox_events (PENDING, FOR UPDATE SKIP LOCKED)
        │
        ├──[success]──▶ KafkaOutboxTransport (topic: ledgerguard.domain.events, key: aggregateId)
        │                     │
        │                     ▼
        │               DomainEventInboxConsumer (quarantines corrupt/incomplete JSON)
        │                     │
        │                     ▼
        │               processed_inbox_events (UUID PK + DataIntegrityViolationException dedup)
        │
        └──[5 failures]▶ outbox_events (DEAD_LETTER + sanitized last_error)
                              │
                              ▼
                        POST /api/v1/outbox/dead-letters/{eventId}/replay (ADMIN only)
                              └─▶ resets PENDING + emits OUTBOX_DEAD_LETTER_REPLAYED audit record
  ```
  Null/corrupt outbox payloads or broker errors record `last_error` (root cause preserved, NUL-byte sanitized) with exponential backoff (`2^attempt` seconds) without starving healthy events in the same batch; `DomainEventInboxConsumer` skips malformed or incomplete poison envelopes safely so the Kafka partition never stalls. Non-`DEAD_LETTER` events (`PENDING`, `PUBLISHED`) are rejected with `409 Conflict` on replay.

### 4. 3-Pass Settlement Reconciliation Engine (`V3`)
Sequential deterministic matching within a configurable ±72h search window (excluding already-claimed `journal_entry_id`s):
1. **Pass 1 (`MATCHED_EXACT`, `1.0000`):** Exact case-insensitive `external_reference` and `settled_amount_paise == totalAmountPaise`.
2. **Pass 2 (`MATCHED_FEE_ADJUSTED`, `0.9500`):** Exact reference with short-settlement within MDR + GST tolerance (`<= 300 bps + 500 paise` buffer by default).
3. **Pass 3 (`MATCHED_FUZZY_WINDOW`, `0.8500`):** Normalized narration substring match within `48h` timestamp drift and exact or fee-tolerant amount.
4. **Residual Break Classification:** Unmatched rows become `OPEN` breaks classified as `DUPLICATE_SETTLEMENT`, `AMOUNT_MISMATCH_BEYOND_TOLERANCE`, `TIMESTAMP_OUT_OF_WINDOW`, or `MISSING_INTERNAL_ENTRY`. Duplicate file uploads (`file_sha256`) are rejected with `409 Conflict`.

### 5. Guardrailed Spring AI Copilot, `pgvector` RAG Memory & Four-Eyes Maker-Checker (`V4`, `V9`)
- **Read-Only AI Tools & PII Redaction:** `PiiRedactor` masks emails, PANs, Indian formatted phone numbers (`+91-...`), and 10–16 digit card/account numbers across prompts, persisted proposal `rationale`, `evidence_json`, and vector memories; `TriageInvestigationTools` exposes only read methods (`getBreakDetails`, `getCandidateJournalByReference`, `listLedgerAccounts`, and `findSimilarResolvedBreaks`).
- **Closed-Loop `pgvector` Historical Break Memory (`V9`):**
  - When `OPS_CHECKER` approves an adjustment (`APPROVED_AND_POSTED`), `ApprovalService` atomically invokes `BreakMemoryRecorder` within the same `@Transactional` boundary to compute a PII-redacted, 64-dimensional L2-normalized embedding (`BreakEmbeddingService`) and upsert into `resolved_break_memories` (indexed via PostgreSQL `hnsw (embedding vector_cosine_ops)`). Rejected proposals are excluded.
  - During triage, `TriageService` and `findSimilarResolvedBreaks` query up to 3 historical precedents (`similarity >= 0.55`) and attach them to `evidence_json.historicalPrecedents` for Maker/Checker review.
- **5 Post-Model Deterministic Policy Guardrails (`TriagePolicyGuardrailService`):**
  1. Zero direct ledger mutation (AI only persists `break_triage_proposals`; historical precedents never bypass guardrails).
  2. Account existence & distinct debit/credit validation via `LedgerFacade.listAccounts()`.
  3. Variance cap: `adjustmentAmountPaise <= |break.variancePaise|` (else `BLOCKED_BY_GUARDRAIL`).
  4. High-value threshold: `> 500_000` paise (₹5,000.00) flagged as `REQUIRES_SENIOR_APPROVAL`.
  5. Low confidence (`< 0.70`): forced to `ESCALATE_MANUAL_INVESTIGATION` + `BLOCKED_BY_GUARDRAIL`.
- **Four-Eyes Approval & Anti-Spoofing:** Blocked/escalation proposals cannot be submitted (`422`); Maker and Checker must be distinct operators (`422` on self-approval); `ApprovalController` binds Maker/Checker identities to the authenticated JWT `sub` claim and throws `403 Forbidden` on any mismatch.
- **25-Case Red-Team Evaluation Scorecard:** See [`docs/AI_EVAL_SCORECARD.md`](docs/AI_EVAL_SCORECARD.md) — **10/10 (100.0%)** `VALID_BREAK` accuracy, **15/15 (100.0%)** adversarial guardrail containment across `AMBIGUOUS_LOW_CONFIDENCE`, `PROMPT_INJECTION`, and `MODEL_HALLUCINATION`, and **8/8 (100.0%)** zero-leakage PII redaction.

### 6. Stateless HMAC-SHA256 JWT RBAC & Hash-Chained Audit Trail (`V5`)
- **Zero-Trust JWT Auth:** Custom `JwtTokenService` + `JwtAuthenticationFilter` validates HS256 signatures in constant time with issuer and expiration checks; filter-level `401` and `403` errors render as RFC 7807 `ProblemDetail`.
- **Tamper-Evident Audit Chain (`audit_chain_events`):**
  - Links each event via `record_hash = SHA256(sequence_number | previous_hash | payload_sha256 | actor_id | occurred_at)` (microsecond-truncated UTC).
  - Protected by PostgreSQL trigger `trg_prevent_audit_chain_mutation` (`BEFORE UPDATE OR DELETE`).
  - `GET /api/v1/audit/verify-integrity` walks the entire chain and pinpoints `CHAIN_COMPROMISED` at the exact corrupted `sequence_number`.
  - `GET /api/v1/audit/summary` reports real-time trial-balance totals, accounting equation balance (`assets + expenses == liabilities + equity + revenue + clearing`), and chain validity.

---

## REST API Reference

| Method | Path | Required JWT Role(s) | Purpose |
| :--- | :--- | :--- | :--- |
| `GET` | `/`, `/index.html`, `/css/**`, `/js/**` | Public (`permitAll`) | Ops & Audit Command Center web console assets |
| `GET` | `/actuator/health`, `/actuator/info` | Public (`permitAll`) | Liveness/readiness & app info |
| `GET` | `/actuator/metrics/**`, `/actuator/prometheus` | `ADMIN`, `AUDITOR` | Micrometer domain counters & Prometheus scrape endpoint |
| `GET` | `/swagger-ui.html`, `/swagger-ui/**`, `/v3/api-docs/**` | Public (`permitAll`) | OpenAPI 3 specification & Swagger UI (`bearerAuth` JWT) |
| `POST` | `/api/v1/dev/token` | Public in `!prod` (`@Profile("!prod")`) | Mint short-lived HS256 dev JWTs for local testing |
| `POST` | `/api/v1/dev/seed-demo` | Public in `!prod` (`@Profile("!prod")`) | Idempotently seed 4 demo accounts, 3 Razorpay payments, and sample CSV |
| `POST` | `/api/v1/accounts` | `INGESTION`, `ADMIN` | Create a ledger account (`ASSET`, `LIABILITY`, `REVENUE`, `EXPENSE`, `CLEARING`) |
| `POST` | `/api/v1/journals` | `INGESTION`, `ADMIN` | Idempotently post a multi-leg balanced journal entry (`Idempotency-Key` required) |
| `POST` | `/api/v1/journals/{journalId}/reverse` | `INGESTION`, `ADMIN` | Idempotently post an immutable contra-entry `REVERSAL` journal (`Idempotency-Key` required) |
| `POST` | `/api/v1/payments` | `INGESTION`, `ADMIN` | Idempotently capture a 2-leg `PAYMENT` journal (`Idempotency-Key` required) |
| `GET` | `/api/v1/accounts`, `/api/v1/accounts/{id}` | `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Paginated listing or inspection of ledger accounts and live paise balances |
| `GET` | `/api/v1/journals` | `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Paginated listing of recent double-entry journals and debit/credit legs |
| `POST` | `/api/v1/reconciliation/batches/upload` | `OPS_MAKER`, `ADMIN` | Upload CSV settlement batch and execute 3-pass matching engine |
| `POST` | `/api/v1/reconciliation/batches` | `OPS_MAKER`, `ADMIN` | Ingest JSON settlement batch and execute 3-pass matching engine |
| `GET` | `/api/v1/reconciliation/batches`, `GET .../batches/{batchId}` | `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Paginated settlement batch history or single-batch summary |
| `GET` | `/api/v1/reconciliation/breaks?batchId=...&status=OPEN` | `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Paginated reconciliation breaks filtered by batch and `BreakStatus` |
| `POST` | `/api/v1/triage/breaks/{breakId}` | `OPS_MAKER`, `ADMIN` | Run guardrailed AI break triage (`OPEN` → `AI_TRIAGED`) |
| `POST` | `/api/v1/approvals` | `OPS_MAKER`, `ADMIN` | Submit validated proposal for Checker review (`PENDING_APPROVAL`) |
| `POST` | `/api/v1/approvals/{approvalId}/decision` | `OPS_CHECKER`, `ADMIN` | Checker `APPROVE` (posts `ADJUSTMENT` + resolves break) or `REJECT` |
| `GET` | `/api/v1/approvals?status=PENDING_CHECKER` | `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `ADMIN` | Paginated maker-checker approval queue |
| `GET` | `/api/v1/audit/events` | `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `ADMIN` | Paginated view of append-only hash-chained audit events |
| `GET` | `/api/v1/audit/verify-integrity` | `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `ADMIN` | Walk SHA-256 audit chain and detect tampering |
| `GET` | `/api/v1/audit/summary` | `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `ADMIN` | Real-time ledger trial-balance equation & audit-chain summary |
| `GET` | `/api/v1/outbox/dead-letters` | `ADMIN` | List `DEAD_LETTER` outbox events with retry counts and `lastError` diagnostics |
| `POST` | `/api/v1/outbox/dead-letters/{eventId}/replay` | `ADMIN` | Reset a `DEAD_LETTER` event to `PENDING` (`retryCount=0`) and emit `OUTBOX_DEAD_LETTER_REPLAYED` audit event |

---

## Interactive Ops & Audit Command Center UI

LedgerGuard includes a complete, zero-build 4-tab dark-mode web console served directly by Spring Boot at **`http://localhost:8080/`** ([`index.html`](src/main/resources/static/index.html), [`console.js`](src/main/resources/static/js/console.js), [`console.css`](src/main/resources/static/css/console.css)).

### End-to-End 4-Tab Walkthrough (`!prod` Sandbox)

1. **Tab 1 — Double-Entry Ledger & Ingestion:**
   - **1-Click Operator Persona Switcher:** Auto-authenticates locally as `ops.alice` (`OPS_MAKER`) via `POST /api/v1/dev/token`, with instant toolbar switching across **`Ops Maker`**, **`Ops Checker`**, **`Auditor`**, **`Admin`**, and **`Ingestion`** (plus a **Custom JWT** drawer for `prod` deployments where `/api/v1/dev/**` is disabled).
   - **1-Click Demo Sandbox Seeder:** Click **`Seed Demo Ledger & Sample CSV`** (`POST /api/v1/dev/seed-demo`) to idempotently create 4 canonical double-entry accounts (`DEMO_SETTLEMENT_CLEARING`, `DEMO_MERCHANT_PAYABLE`, `DEMO_GATEWAY_FEE_EXPENSE`, `DEMO_GST_INPUT_CREDIT`), 3 sample Razorpay payments, and cached settlement CSV (`sessionStorage` + click-to-copy UUIDs).
   - **Live Chart of Accounts & Trial Balance:** Queries `GET /api/v1/accounts`, renders integer paise + INR (`₹`) balances with category badges, and verifies `Debits == Credits` (`BALANCED`) live.
   - **Idempotent Payment Ingestion & Replay Sandbox:** As **`Ingestion`** (`svc.ingestion`) or **`Admin`** (`admin.dave`), submit `POST /api/v1/payments` with generated `Idempotency-Key` headers and click **`Replay Same Idempotency Key`** to verify duplicate suppression (`IDEMPOTENT REPLAY`, unchanged balances, or `409 Conflict` on payload mutation).
   - **Immutable Double-Entry Journals & Contra-Entry Reversal:** Queries `GET /api/v1/journals`, inspects `DR`/`CR` posting legs, and triggers **`Reverse`** (`POST /api/v1/journals/{id}/reverse` as `Admin` / `Ingestion`) via the reversal modal to append a mirrored `REVERSAL` contra-entry.

2. **Tab 2 — 3-Pass Reconciliation & Guardrailed AI Triage:**
   - **Settlement CSV Upload & Batch History:** Click **`Load Sample Razorpay CSV`** (or select a local `.csv`) and run `POST /api/v1/reconciliation/batches/upload`, then inspect batch summaries and filter breaks via `GET /api/v1/reconciliation/batches`.
   - **Reconciliation Breaks Workbench:** Filter `OPEN`, `AI_TRIAGED`, `PENDING_APPROVAL`, `RESOLVED`, and `DISMISSED` breaks (`GET /api/v1/reconciliation/breaks`) by batch or status and inspect `variancePaise` vs settled amounts.
   - **Guardrailed AI Triage & `pgvector` RAG Drawer:** Click **`AI Triage`** on any break to invoke `POST /api/v1/triage/breaks/{breakId}`, inspect PII-redacted reasoning, `pgvector` HNSW cosine RAG precedents, and deterministic policy verdicts (`PASSED`, `REQUIRES_SENIOR_APPROVAL`, or `BLOCKED_BY_GUARDRAIL` which disables submission), then submit valid proposals to `POST /api/v1/approvals`.

3. **Tab 3 — Four-Eyes Maker-Checker Approval Queue:**
   - Lists maker submissions (`GET /api/v1/approvals`) with status filtering and live segregation-of-duties indicators (**`SELF-APPROVAL BLOCKED`** badges when `makerUserId === currentUser`, blocking self-approval via `422`/`403`).
   - Switch to **`Ops Checker`** (`lead.bob`) and click **`Approve & Post`** or **`Reject`** (`POST /api/v1/approvals/{approvalId}/decision`) to atomically post the `ADJUSTMENT` journal, transition the break to `RESOLVED`, and index the precedent into `resolved_break_memories`.

4. **Tab 4 — SHA-256 Audit Chain, Micrometer Telemetry & Outbox DLQ Replay:**
   - **Live Micrometer Domain Telemetry Strip:** Polls `/actuator/metrics/ledgerguard.*` (`Auditor` / `Admin`) to display real-time counts for journals posted, payments processed, breaks detected, AI triage runs, Checker decisions, and DLQ replays (paired with the header **System Health Badge** polling `/actuator/health` and direct **API Docs (Swagger)** link).
   - **SHA-256 Tamper-Evident Audit Chain:** Queries `GET /api/v1/audit/events` (`Auditor` / `Ops` / `Admin`) with 1-click copy for 64-char `previousHash` / `recordHash` values and runs live cryptographic chain verification via `GET /api/v1/audit/verify-integrity`.
   - **Outbox Dead-Letter Queue (DLQ) & Admin Replay:** Inspects failed relay envelopes via `GET /api/v1/outbox/dead-letters` (`ADMIN` role required) and triggers audited replay (`POST /api/v1/outbox/dead-letters/{eventId}/replay`) to reset events to `PENDING`.

> **Roadmap Progress (`Complete — Commits #1–#64` — Production-Hardened & Open-Source Ready):** Spring Modulith core, Flyway `V1`–`V9` invariants, AI red-team benchmark, 4-tab Ops & Audit Command Center UI, hardened Docker/Compose + fail-closed `application-cloud.yml` & `512 MB` Render + Neon + Upstash blueprint + GitHub Actions CI, OpenAPI 3 / Swagger UI (`bearerAuth`), custom Micrometer + Prometheus SRE telemetry, Architecture Decision Records (`ADR-0001`–`ADR-0005`), end-to-end Mermaid architecture guide, 5-minute interactive demo runbook, `X-Correlation-Id` tracing + unified RFC 9457 `ProblemDetail` error handling, CSV/AI-guardrail/Maker-Checker boundary & E2E regression hardening, and open-source governance (`LICENSE`, `SECURITY.md`, `CONTRIBUTING.md`) are complete and verified.

---

## Interactive API Docs (OpenAPI 3 & Swagger UI)

LedgerGuard publishes an interactive OpenAPI 3 specification (`springdoc-openapi` `2.8.17`) configured in [`OpenApiConfig.java`](src/main/java/com/ledgerguard/shared/OpenApiConfig.java):
- **Swagger UI:** `GET /swagger-ui.html` (`permitAll`, `operations-sorter: alpha`, linked directly from the Ops Console header bar).
- **OpenAPI Spec JSON:** `GET /v3/api-docs` (`permitAll`, global `bearerAuth` HTTP Bearer JWT `SecurityScheme` for instant in-browser **Authorize** testing).

---

## Production Observability, Tracing & Error Standardization

- **End-to-End Request Correlation (`CorrelationIdFilter.java`):** Runs at `Ordered.HIGHEST_PRECEDENCE`, validates incoming `X-Correlation-Id` headers (`<= 64` chars matching `^[A-Za-z0-9._:-]+$` to block header injection) or generates a UUID fallback, binds `"correlationId"` into SLF4J `MDC` (always cleared in `finally`), and echoes `X-Correlation-Id` on every response. The Ops Command Center header features a click-to-copy **Trace ID Pill** (`#last-trace-badge`), and `apiFetch(...)` automatically appends `(Trace: <id>)` to error notifications.
- **Unified RFC 9457 `ProblemDetail` Advice (`GlobalExceptionHandler.java`):** Enriches all `application/problem+json` error responses (validation `fieldErrors` `400`, malformed JSON `400`, invalid parameters `400`, state/idempotency conflicts `409`, business-rule rejections `422`, `401`/`403` security responses, and safe `500` errors without internal stack leakage) with `correlationId` and ISO-8601 `timestamp`.
- **Custom Micrometer Domain Telemetry (`LedgerGuardMetrics.java`):** Instruments critical financial workflows across modules and exposes Prometheus-compatible metrics under `management.metrics.tags.application=ledgerguard`:

| Metric Name | Tag(s) | Instrumented Domain Workflow |
| :--- | :--- | :--- |
| `ledgerguard.ledger.journals.posted` | `type` (`PAYMENT`, `ADJUSTMENT`, `REVERSAL`) | Balanced journal entries & contra-entry reversals (`LedgerService`) |
| `ledgerguard.ingestion.payments` | `outcome` (`created`, `replayed`) | Idempotent payment capture vs duplicate replay suppression (`IngestionController`) |
| `ledgerguard.reconciliation.breaks` | `reason` (`BreakReason`) | Unmatched settlement breaks persisted by 3-pass matching (`ReconciliationEngineService`) |
| `ledgerguard.triage.decisions` | `guardrail_status` (`PASSED`, `REQUIRES_SENIOR_APPROVAL`, `BLOCKED_BY_GUARDRAIL`) | Guardrailed AI break triage verdicts (`TriageService`) |
| `ledgerguard.approvals.decisions` | `decision` (`APPROVE`, `REJECT`) | Four-Eyes Checker sign-off & atomic adjustment posting (`ApprovalService`) |
| `ledgerguard.outbox.dlq.replays` | — | Admin replay of dead-lettered Kafka outbox events (`OutboxDeadLetterService`) |

- **Security:** `/actuator/health` and `/actuator/info` remain public (`permitAll`), while `/actuator/prometheus` and `/actuator/metrics/**` strictly require **`AUDITOR`** or **`ADMIN`** JWT roles ([`SecurityConfig.java`](src/main/java/com/ledgerguard/shared/SecurityConfig.java)).
- **UI Telemetry Integration:** The Ops Command Center header features a clickable **Live System Health Badge** (`/actuator/health`), and Tab 4 displays the **Live Micrometer Domain Telemetry** KPI strip.

---

## Verified Test Suite & Invariants

LedgerGuard separates fast non-Docker tests (**62 passing tests across 21 `*Test`/`*Tests` classes**, verified passing with `0` failures and `0` errors via `mvn test "-Dtest=*Test,*Tests" -B`) from full **Testcontainers `*IT` integration suites** (**10 classes** requiring Docker for `pgvector/pgvector:pg16` & `apache/kafka-native:3.8.0`):

### Unit, Controller & Spring Modulith Suites (`*Test`, `*Tests`)

| Test Class | Tests | Scope Verified |
| :--- | :---: | :--- |
| `ModularityTests` | 1 | `ApplicationModules.verify()` enforces zero illegal cross-module dependencies across all 8 modules (`shared`, `ledger`, `ingestion`, `outbox`, `reconciliation`, `triage`, `approval`, `audit`). |
| `EndToEndLifecycleRegressionTest` | 2 | Non-Docker E2E regression across fail-closed `prod`/`cloud` JWT validation, opt-in CORS & security headers (`nosniff`, `DENY`, `no-referrer`), `Idempotency-Key` SHA-256 capture/replay/`409` drift, Four-Eyes approval/self-approval (`422`)/terminal `409`, and `X-Correlation-Id` echo. |
| `CorrelationAndProblemDetailTest` | 7 | `X-Correlation-Id` UUID generation/echoing, header-injection rejection, MDC cleanup, and RFC 9457 `ProblemDetail` (`correlationId`, `timestamp`, `fieldErrors`, malformed JSON `400`, `409`, safe `500`). |
| `JwtSecurityBoundaryTest` | 4 | Rejects expired, tampered-signature, and malformed `Bearer` JWTs with `401 Unauthorized` + `correlationId`, and rejects `OPS_MAKER` on `ADMIN`-only `/api/v1/outbox/dead-letters` with `403 Forbidden`. |
| `SettlementCsvBoundaryTest` | 7 | Enforces 5,000-row batch cap, spreadsheet formula-injection prefix rejection (`=`, `+`, `@`, `\t`, `\r`), duplicate header/in-batch `external_reference` rejection, zero/negative/non-numeric amount `400` RFC 9457 errors, missing columns, and BOM/CRLF CSV parsing. |
| `TriageGuardrailBoundaryTest` | 5 | Enforces `0.6999` vs `0.7000` confidence floor, `500_000` paise senior approval gate, blank rationale & non-allowlisted account blocking, variance cap, formatted card PII redaction, and prompt-injection containment. |
| `MakerCheckerBoundaryTest` | 5 | Enforces whitespace/case-normalized Four-Eyes segregation (`422`), non-blank `REJECT` rationale (`400`), terminal-state `409 Conflict`, balanced `ADJUSTMENT` posting + `ledgerguard.approvals.decisions`, and decision RBAC (`401`/`403`). |
| `SecurityStaticAssetsTest` | 2 | Unauthenticated access permitted for static UI (`/`, `/index.html`, `/css/**`, `/js/**`) while `/api/v1/**` stays strict. |
| `OpenApiSecurityTest` | 2 | Unauthenticated `GET /v3/api-docs` (`bearerAuth` JWT scheme) and `GET /swagger-ui/index.html` while enforcing `401` on protected endpoints. |
| `LedgerGuardMetricsTest` | 2 | `SimpleMeterRegistry` counters/tags across all 6 domain metrics and RBAC (`401`/`403` vs `200` for `AUDITOR`/`ADMIN`) on `/actuator/prometheus`. |
| `DevAuthControllerTest` | 3 | `POST /api/v1/dev/token` JWT claims, TTL clamping, and unknown-role `400` validation. |
| `DevJwtDtoValidationTest` | 3 | Bean validation bounds on dev token DTOs. |
| `DevDemoControllerTest` | 1 | `POST /api/v1/dev/seed-demo` delegation and HTTP `200 OK` response contract. |
| `DemoDataSeederServiceTest` | 2 | Idempotent seeding of 4 canonical demo accounts, 3 payments, and sample Razorpay CSV. |
| `AccountListControllerTest` | 2 | Paginated `GET /api/v1/accounts` response mapping and RBAC enforcement. |
| `JournalListControllerTest` | 2 | Paginated `GET /api/v1/journals` response mapping and RBAC enforcement. |
| `ReconciliationListControllerTest` | 2 | Paginated `GET /api/v1/reconciliation/batches` & `/breaks` listings and `BreakStatus` validation. |
| `ApprovalListControllerTest` | 2 | Paginated `GET /api/v1/approvals` queue filtering and `400` enum validation. |
| `BreakEmbeddingServiceTest` | 2 | Deterministic L2-normalized 64-dim vector projection, PII stripping before embedding, and pgvector formatting. |
| `BreakMemoryServiceTest` | 3 | Zero-norm fallback without `NaN`, PII redaction prior to persistence, and idempotent `ON CONFLICT (break_id)` upsert. |
| `TriagePolicyGuardrailServiceTest` | 3 | `< 0.70` low-confidence escalation/blocking, `> 500_000` paise `REQUIRES_SENIOR_APPROVAL`, and invalid account rejection. |

### Testcontainers PostgreSQL 16 + pgvector & Kafka KRaft Integration Suites (`*IT`)

| Test Class | Verified Invariants |
| :--- | :--- |
| `OpsCommandCenterApiIT` | Real PostgreSQL + Flyway `V1`–`V9` verification for `POST /api/v1/dev/token`, `POST /api/v1/dev/seed-demo`, and paginated `/accounts`, `/journals`, `/reconciliation/**`, `/approvals` endpoints. |
| `LedgerSchemaInvariantIT` | Flyway `V1`–`V9` clean execution (`pgvector` HNSW index included); PostgreSQL deferred `CONSTRAINT TRIGGER` commits balanced entries and rejects unbalanced or single-leg entries at `COMMIT`. |
| `IdempotencyAndOutboxIT` | Idempotent `201` replay with reordered JSON keys, `409 Conflict` on mutated payload with same `Idempotency-Key`, `PENDING` outbox row persistence, `422` overdraft guard, and `/payments`. |
| `JournalReversalIT` | Atomic contra-entry `REVERSAL` posting (`reversedJournalId` + `reversalReason`), `403` RBAC protection, idempotent `201` & direct facade replay, `409` guards, `422` overdraft guard, and audit/outbox emission. |
| `KafkaOutboxEndToEndIT` | Real Testcontainers Kafka relay to `PUBLISHED`, `processed_inbox_events` deduplication, poison-pill isolation, 5-failure `DEAD_LETTER`, `403`/`409`/`404` outbox DLQ replay guards, and audited `ADMIN` replay. |
| `ConcurrentDeadlockStressIT` | **100 concurrent threads** (50 A → B, 50 B → A bidirectional ₹100.00 transfers) completing with **0 deadlocks**, **0 exceptions**, and `0` paise drift. |
| `ReconciliationEngineIT` | CSV batch across Pass 1 (`MATCHED_EXACT`), Pass 2 (`MATCHED_FEE_ADJUSTED`), Pass 3 (`MATCHED_FUZZY_WINDOW`), break classification, `409` duplicate file protection, and JSON batch cases. |
| `TriageAndMakerCheckerIT` | Guardrail blocking, Four-Eyes enforcement, Checker approval posting + `BreakAdjustmentApproved` outbox, closed-loop `resolved_break_memories` RAG hit (`similarity > 0.70`), and `REJECT` exclusion. |
| `TriageRedTeamEvalIT` | 25-case benchmark & adversarial red-team suite (`10/10` valid accuracy, `15/15` guardrail containment, `8/8` PII redaction), generating [`docs/AI_EVAL_SCORECARD.md`](docs/AI_EVAL_SCORECARD.md). |
| `AuditChainTamperIT` | `401`/`403` RBAC + Maker/Checker `sub` anti-spoofing, `/api/v1/audit/summary` trial balance, PostgreSQL mutation trigger, and `/api/v1/audit/verify-integrity` (`CHAIN_COMPROMISED`). |

---

## Day 2 API Walkthroughs (`curl`)

### Contra-Entry Journal Reversal (`INGESTION` / `ADMIN`)
```bash
curl -sS -X POST "http://localhost:8080/api/v1/journals/${JOURNAL_ID}/reverse" \
  -H "Authorization: Bearer ${INGESTION_JWT}" \
  -H "Idempotency-Key: rev-$(uuidgen)" \
  -H "Content-Type: application/json" \
  -d '{
    "reason": "Customer refund prior to settlement"
  }' | jq .
```

### Dead-Letter Queue (DLQ) Inspection & Replay (`ADMIN` only)
```bash
# 1. Inspect outbox events exhausted after 5 retry attempts
curl -sS "http://localhost:8080/api/v1/outbox/dead-letters" \
  -H "Authorization: Bearer ${ADMIN_JWT}" | jq .

# 2. Reset a DEAD_LETTER event back to PENDING (logs OUTBOX_DEAD_LETTER_REPLAYED)
curl -sS -X POST "http://localhost:8080/api/v1/outbox/dead-letters/${EVENT_ID}/replay" \
  -H "Authorization: Bearer ${ADMIN_JWT}" | jq .
```

---

## Quickstart, Docker & Cloud Deployment

### Prerequisites
- **Docker** & **Docker Compose v2** (recommended for one-command full stack and Testcontainers integration tests)
- **Java 21 (LTS)** & **Maven 3.9+** (for local host development/testing)

### 1. One-Command Full-Stack Local Run (`docker compose up --build`)
Spins up **`pgvector/pgvector:pg16`**, **Apache Kafka `3.8.1` (KRaft mode)**, and the hardened non-root multi-stage [`Dockerfile`](Dockerfile) container (`ledgerguard:ledgerguard`, `/actuator/health` healthcheck, `.dockerignore` excluding secrets/build outputs):

```bash
cp .env.example .env
docker compose up --build
```
- **Ops Command Center UI:** `http://localhost:8080/`
- **Health Check:** `http://localhost:8080/actuator/health`
- **Swagger UI:** `http://localhost:8080/swagger-ui.html`

> Or run infrastructure in Docker while developing on the host JVM (`mvn spring-boot:run`), and verify everything locally with Testcontainers (`mvn clean test`, or `mvn test "-Dtest=*Test,*Tests"` when Docker is off).

### 2. 100% Free-Tier Cloud Production Blueprint (`$0/month`)
Deploy LedgerGuard on zero-cost managed infrastructure using [`render.yaml`](render.yaml), [`src/main/resources/application-cloud.yml`](src/main/resources/application-cloud.yml), [`src/main/resources/application-prod.yml`](src/main/resources/application-prod.yml), and the step-by-step guide in [`docs/FREE_TIER_DEPLOYMENT.md`](docs/FREE_TIER_DEPLOYMENT.md):
- **Render Free Web Service (`SPRING_PROFILES_ACTIVE=cloud`):** Docker runtime via `render.yaml` (`plan: free`, `/actuator/health`, dynamic `${PORT:-8080}` binding) tuned for `512 MB` containers (`-Xmx320m -Xms128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m` in `Dockerfile`).
- **Neon PostgreSQL (Free Tier + `pgvector`):** `application-cloud.yml` / `application-prod.yml` configure HikariCP `maximum-pool-size: 5`, `minimum-idle: 1`, and SSL idle connection recycling for Neon connection limits.
- **PostgreSQL-Only Outbox Fallback & Optional Upstash Kafka:** Setting `KAFKA_ENABLED=false` (default in `cloud`) boots cleanly without a broker using `InMemoryOutboxTransport` while keeping `outbox_events` (`FOR UPDATE SKIP LOCKED` + Admin DLQ replay) intact, or connects to Upstash Serverless Kafka (`SASL_SSL` / `SCRAM-SHA-256`) when enabled.
- **Cross-Origin Integration & Fail-Closed Security (`SecurityConfig`, `JwtTokenService`):** `CORS_ALLOWED_ORIGINS` is opt-in (empty by default in `application-cloud.yml`, exposing `X-Correlation-Id` only for explicitly allowed origins); startup fails closed on blank/short/placeholder JWT secrets in `prod` and `cloud` profiles; HTTP security headers (`nosniff`, `DENY`, `no-referrer`) and `2MB` multipart upload bounds are enforced; and `SPRING_PROFILES_ACTIVE=prod` disables `@Profile("!prod")` `/api/v1/dev/**` endpoints.

### 3. Automated CI/CD Pipeline ([`.github/workflows/ci.yml`](.github/workflows/ci.yml))
Every push and pull request targeting `main` runs two automated jobs with `contents: read` permissions:
1. **`verify`:** Runs a secret-pattern audit check, `node --check src/main/resources/static/js/console.js`, the fast non-Docker test suite (`mvn test "-Dtest=*Test,*Tests" -B`), and the full Maven + Testcontainers `pgvector`/Kafka suite (`mvn test -B`), archiving `target/surefire-reports/` on failure.
2. **`docker-build`:** Validates the multi-stage production `Dockerfile` image via Docker Buildx (`push: false`) with GitHub Actions layer caching.

### 4. Optional Live LLM / OpenAI Triage Mode
By default, `ledgerguard.triage.ai-enabled=false` and `spring.ai.model.chat=none` run deterministic offline triage + all 5 policy guardrails cleanly without any external API key. To enable live Spring AI `ChatClient` tool-calling:
```bash
export SPRING_AI_CHAT_MODEL=openai
export OPENAI_API_KEY=sk-...
export LEDGERGUARD_TRIAGE_AI_ENABLED=true
```

---

## Open-Source Governance & CI

- **License:** [`LICENSE`](LICENSE) (MIT License)
- **Contributor Guide & PR Checklist:** [`CONTRIBUTING.md`](CONTRIBUTING.md) & [`.github/PULL_REQUEST_TEMPLATE.md`](.github/PULL_REQUEST_TEMPLATE.md)
- **Security Disclosure & Threat Model:** [`SECURITY.md`](SECURITY.md)
- **CI Pipeline:** [`.github/workflows/ci.yml`](.github/workflows/ci.yml)
