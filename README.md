# LedgerGuard

[![LedgerGuard CI](https://github.com/Yuvaraj-ui132/Ledgerguard/actions/workflows/ci.yml/badge.svg)](https://github.com/Yuvaraj-ui132/Ledgerguard/actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21-ED8B00?style=flat-square&logo=openjdk&logoColor=white)
![Spring Boot 3.4](https://img.shields.io/badge/Spring_Boot-3.4-6DB33F?style=flat-square&logo=springboot&logoColor=white)
![PostgreSQL 16 + pgvector](https://img.shields.io/badge/PostgreSQL_16-%2B_pgvector-4169E1?style=flat-square&logo=postgresql&logoColor=white)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)

**LedgerGuard** is an idempotent, double-entry core ledger and automated settlement reconciliation engine with guardrailed AI exception triage and Four-Eyes Maker-Checker governance. Built on **Java 21**, **Spring Boot 3.4**, **Spring Modulith**, **PostgreSQL 16 (`pgvector`)**, and **Apache Kafka**, it enforces zero-sum accounting invariants directly at the PostgreSQL storage boundary while confining LLM-assisted triage behind deterministic policy guardrails and human sign-off.

---

## System Architecture & Module Boundaries

LedgerGuard is structured as **8 strictly encapsulated Spring Modulith bounded contexts** under `com.ledgerguard`. Entities and Spring Data repositories remain package-private inside each module; cross-module integration occurs exclusively via public facade interfaces and immutable DTO records, verified continuously by `ApplicationModules.verify()` (`ModularityTests`).

```mermaid
graph TD
    subgraph API["HTTP Security, Rate Limiting, Correlation & Ops Console"]
        SEC["SecurityConfig (HS256 JWT / RBAC / Rate Limit / Opt-in CORS)"]
        CID["CorrelationIdFilter (MDC X-Correlation-Id)"]
        UI["Ops & Audit Console (Self-Hosted CSS + Swagger /v3/api-docs)"]
    end

    subgraph Modules["Spring Modulith Bounded Contexts"]
        ING["ingestion (Idempotent REST + SHA-256 Key Locks)"]
        LED["ledger (Single-Currency Double-Entry + UUID Locks)"]
        OUT["outbox (SKIP LOCKED Relay + Inbox Dedup + DLQ)"]
        REC["reconciliation (3-Pass Matcher + V12 Unique Index + Batch Limits)"]
        TRI["triage (Zero-PII Tools + pgvector RAG + 5 Guardrails)"]
        APP["approval (Four-Eyes Maker-Checker + SENIOR_CHECKER Gate)"]
        AUD["audit (Keyed HMAC-SHA256 Chain + Paged Integrity Walk)"]
        SHR["shared (OPEN Kernel: Security, RateLimit, ProblemDetail, Metrics)"]
    end

    PG[("PostgreSQL 16 + pgvector\n(Triggers, Advisory Locks, HNSW)")]
    KFK[("Apache Kafka\n(Optional in cloud profile)")]
    AI["Spring AI / Deterministic Fallback"]

    SEC --> ING & LED & REC & TRI & APP & AUD & OUT
    ING --> LED
    ING --> OUT
    REC --> LED
    REC --> OUT & AUD
    TRI --> REC & LED & AUD & AI
    APP --> TRI & REC & LED & OUT & AUD
    LED & AUD --> PG
    OUT --> PG & KFK
```

| Module | Responsibility | Flyway Migrations |
| :--- | :--- | :--- |
| `shared` | `OPEN` kernel: constant-time HMAC-SHA256 JWT validation, fail-closed `prod`/`cloud` startup checks, `ApiRateLimitFilter` (`300 req/min`), opt-in CORS, security headers, `CorrelationIdFilter`, RFC 9457 `GlobalExceptionHandler`, `LedgerGuardMetrics`, `OpenApiConfig` | — |
| `ledger` | Chart of accounts, single-currency `POSTED` & contra-entry `REVERSAL` journals, canonical ascending UUID row locking, asset overdraft protection, trial balance snapshot SPI | `V1`, `V2`, `V6`, `V8`, `V10`, `V11` |
| `ingestion` | Idempotent `/api/v1/accounts`, `/journals` (`INGESTION` restricted to `PAYMENT`), `/journals/{id}/reverse`, `/payments` with SHA-256 canonical payload locking (`201` replay / `409` drift) | `V1` |
| `outbox` | `Propagation.MANDATORY` domain event persistence, `FOR UPDATE SKIP LOCKED` relay (`InMemoryOutboxTransport` / `KafkaOutboxTransport`), idempotent inbox consumer, poison-pill isolation, `ADMIN` DLQ replay | `V1`, `V7`, `V10` |
| `reconciliation` | Settlement CSV/JSON batch ingestion (`file_sha256` dedup, `5,000`-row CSV / `1,000`-item JSON caps, formula-injection guard, `V12` single-claim uniqueness), currency-checked 3-pass matcher, `RECONCILIATION_BATCH_UPLOADED` audit events | `V3`, `V10`, `V12` |
| `triage` | Zero-PII prompt, `@Tool`, & `pgvector` redaction (`PiiRedactor` + `TriageInvestigationTools`), HNSW cosine memory, 5 post-model policy guardrails | `V4`, `V9` |
| `approval` | Maker submission, Checker decision (`SENIOR_CHECKER` required for `REQUIRES_SENIOR_APPROVAL`), Four-Eyes segregation of duties (`422` self-approval guard), atomic `ADJUSTMENT` journal posting, closed-loop RAG indexing | `V4`, `V10` |
| `audit` | Append-only keyed **HMAC-SHA256** `audit_chain_events` protected against `UPDATE`/`DELETE`/`TRUNCATE` (`V11`), constant-memory paged integrity verification (`500` rows/page), live accounting equation summary | `V5`, `V11` |

- **End-to-End Architecture & Sequence Diagrams:** [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- **Architecture Decision Records (`ADR-0001` – `ADR-0005`):** [`docs/adr/README.md`](docs/adr/README.md)
- **AI Guardrail & Red-Team Benchmark (`25/25`):** [`docs/AI_EVAL_SCORECARD.md`](docs/AI_EVAL_SCORECARD.md)

---

## Core Financial & Security Invariants

1. **Integer Paise, Single-Currency & Deferred DB Triggers (`V1`, `V2`, `V11`):** All monetary values are stored and calculated exclusively in integer minor units (`BIGINT` paise, zero floating-point types in financial paths). Deferred constraint triggers verify both `SUM(DEBIT) == SUM(CREDIT)` (`trg_enforce_journal_entry_balance`) and strict currency consistency across journal, postings, and accounts (`trg_enforce_journal_currency_consistency`, complemented by `422` Java domain validation).
2. **Deadlock-Free Concurrency & Immutable Reversals (`V6`, `V8`):** Multi-account journal postings acquire `PESSIMISTIC_WRITE` row locks sorted in canonical ascending `UUID` order (verified deadlock-free under 100 concurrent threads in `ConcurrentDeadlockStressIT`). Corrections append linked `REVERSAL` contra-entries (`OPS_CHECKER` / `SENIOR_CHECKER` / `ADMIN` only; `INGESTION` is restricted to `PAYMENT` capture).
3. **SHA-256 Payload-Bound `Idempotency-Key`:** State-mutating ingestion routes canonicalize JSON requests into a deterministic SHA-256 digest and lock the key row (`INSERT ... ON CONFLICT DO NOTHING` + `SELECT ... FOR UPDATE`), returning the cached `201` response on identical retries or `409 Conflict` on payload drift.
4. **Transactional Outbox (`SKIP LOCKED`) & DLQ Recovery (`V1`, `V7`):** Domain events commit atomically with ledger/reconciliation mutations, relay asynchronously in batches of 50 with exponential backoff, deduplicate consumers via `processed_inbox_events`, and isolate exhausted failures (`DEAD_LETTER`) for audited `ADMIN` replay.
5. **3-Pass Settlement Reconciliation, Concurrent Uniqueness & Injection Defense (`V3`, `V12`, `SettlementCsvParser`):** Matches settlement batches sequentially across exact reference (`1.0000`), MDR + GST fee tolerance (`0.9500`), and exact delimited token/amount narration within a configurable drift window (`0.8500`) — requiring matching currency across all passes (`V12` partial unique index prevents concurrent journal double-claims). Rejects `> 5,000` CSV rows, `> 1,000` JSON items, `> 2MB` multipart uploads, and spreadsheet formula prefixes (`=`, `+`, `@`, `\t`, `\r`).
6. **Zero-PII `pgvector` RAG & Deterministic Guardrails (`V4`, `V9`):** `PiiRedactor` masks emails, PANs, Indian phone numbers, formatted 12-digit Aadhaar numbers, and 10–16 digit/formatted card numbers across prompts, `SpringAiTriageModelClient`, embeddings, persistence, and all 4 `@Tool` methods in `TriageInvestigationTools`. `TriagePolicyGuardrailService` enforces read-only AI proposals gated by a `0.7000` confidence floor, variance cap, active account allowlist, ₹5,000 `SENIOR_CHECKER` threshold, and non-blank rationale (`25/25` red-team containment in `TriageRedTeamEvalIT`).
7. **Four-Eyes Governance, Rate Limiting, Self-Hosted UI & Keyed HMAC Audit (`V5`, `V11`):** Enforces case/whitespace-normalized Maker-Checker separation (`422`), `SENIOR_CHECKER` enforcement for `REQUIRES_SENIOR_APPROVAL` (`403` for `OPS_CHECKER`), `@Profile({"local", "dev", "test"})` lock on `/api/v1/dev/**`, fail-closed `prod`/`cloud` secret validation, `ApiRateLimitFilter` (`429` ProblemDetail), opt-in CORS, security headers + self-hosted zero-CDN console CSS (`console.css`), localhost-bound `docker-compose.yml` ports (`127.0.0.1`), and a keyed **HMAC-SHA256** audit chain verified in 500-row pages (`BEFORE UPDATE OR DELETE OR TRUNCATE`, zero bypass GUCs).

---

## Quickstart

### Prerequisites
- **Java 21 (LTS)** & **Maven 3.9+**
- **Docker & Docker Compose v2** (for full-stack container startup and Testcontainers `*IT` integration suites)
- **Node.js 20+** (for static UI script verification)

### 1. Local Full Stack (`Docker Compose`)

Starts **`pgvector/pgvector:pg16`**, **Apache Kafka `3.8.1` (KRaft mode)**, and the non-root multi-stage LedgerGuard container (host ports bound strictly to `127.0.0.1`):

```bash
cp .env.example .env
docker compose up --build
```

- **Operations & Audit Command Center UI:** `http://localhost:8080/`
- **Interactive Swagger UI (OpenAPI 3 + `bearerAuth`):** `http://localhost:8080/swagger-ui.html`
- **Actuator Health Probe:** `http://localhost:8080/actuator/health`

### 2. Automated Verification Suites

**Fast non-Docker suite** (**88 tests across 29 `*Test`/`*Tests` classes**, including Spring Modulith boundary verification, fail-closed `cloud`/`prod`/unset dev locks, keyed HMAC-SHA256 audit chain & paged integrity checks, API rate limiting, self-hosted console CSS, CSV/JSON batch & currency boundaries, AI tool PII scrubbing/guardrails, `SENIOR_CHECKER` escalation, and full E2E lifecycle regression):

```bash
mvn test "-Dtest=*Test,*Tests" -B
node --check src/main/resources/static/js/console.js
```

**Full integration suite (requires Docker)** — adds all **10 Testcontainers `*IT` suites** exercising Flyway **`V1`–`V12`**, PostgreSQL `CONSTRAINT TRIGGER`s, `pgvector` HNSW similarity, Kafka KRaft delivery/DLQ replay, 100-thread concurrency, 25-case AI red-team evals, and HMAC-SHA256 tamper/truncate protection:

```bash
mvn test -B
```

---

## API Surface & Operations Console

LedgerGuard embeds a zero-build, zero-CDN 4-tab **Operations & Audit Command Center** at `/` (self-hosted CSS in `/css/console.css`) alongside its OpenAPI 3 specification (`/v3/api-docs`, `/swagger-ui.html`). All `/api/v1/**` endpoints enforce token-bucket rate limiting (`429 Too Many Requests`). Interactive demo instructions are documented in [`docs/DEMO_RUNBOOK.md`](docs/DEMO_RUNBOOK.md).

| Method | Endpoint | Allowed JWT Roles | Purpose |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/accounts` | `INGESTION`, `ADMIN` | Create ledger account (`ASSET`, `LIABILITY`, `REVENUE`, `EXPENSE`, `CLEARING`) |
| `GET` | `/api/v1/accounts`, `.../accounts/{id}` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Paginated accounts & live paise balances |
| `POST` | `/api/v1/payments` | `INGESTION`, `ADMIN` | Idempotent 2-leg single-currency `PAYMENT` capture (`Idempotency-Key`) |
| `POST` | `/api/v1/journals` | `INGESTION` (`PAYMENT` only), `ADMIN` (all types) | Idempotent balanced single-currency journal post |
| `POST` | `/api/v1/journals/{journalId}/reverse` | `OPS_CHECKER`, `SENIOR_CHECKER`, `ADMIN` | Immutable linked contra-entry reversal (`403` for `INGESTION`/`OPS_MAKER`) |
| `GET` | `/api/v1/journals` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Paginated ledger journal entries & legs |
| `POST` | `/api/v1/reconciliation/batches/upload`, `/batches` | `OPS_MAKER`, `ADMIN` | Upload CSV (`<= 5,000` rows) or JSON (`<= 1,000` items) batch (3-pass matcher + audit event) |
| `GET` | `/api/v1/reconciliation/batches`, `/breaks` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Query settlement batches & filter reconciliation breaks |
| `POST` | `/api/v1/triage/breaks/{breakId}` | `OPS_MAKER`, `ADMIN` | Execute PII-redacted `pgvector` RAG triage + policy guardrails |
| `POST` | `/api/v1/approvals` | `OPS_MAKER`, `ADMIN` | Queue validated proposal for Checker review (`PENDING_CHECKER`) |
| `POST` | `/api/v1/approvals/{approvalId}/decision` | `OPS_CHECKER`, `SENIOR_CHECKER` (for `REQUIRES_SENIOR_APPROVAL`), `ADMIN` | Independent Checker `APPROVE` (atomic posting) or `REJECT` |
| `GET` | `/api/v1/approvals` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN` | Paginated Four-Eyes approval queue |
| `GET` | `/api/v1/audit/events`, `/verify-integrity`, `/summary` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN` | Audit HMAC hash-chain inspection, paged verification & trial balance |
| `GET` / `POST` | `/api/v1/outbox/dead-letters/**` | `ADMIN` | Inspect & replay `DEAD_LETTER` outbox events |
| `GET` | `/actuator/health`, `/actuator/prometheus` | Public (`health`) / `ADMIN`, `AUDITOR` (`prometheus`, `metrics`) | Liveness probe & Prometheus domain counters (`ledgerguard.*`) |
| `POST` | `/api/v1/dev/token`, `/api/v1/dev/seed-demo` | Public ONLY under `@Profile({"local", "dev", "test"})` | Local/sandbox JWT minting (incl. `SENIOR_CHECKER`) & idempotent demo seeding |

---

## Cloud Deployment (`cloud` Profile)

LedgerGuard ships with a hardened multi-stage [`Dockerfile`](Dockerfile) tuned for `512 MB` containers (`-Xmx320m -Xms128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m`, dynamic `-Dserver.port=${PORT:-8080}`), a Render blueprint ([`render.yaml`](render.yaml)), and [`application-cloud.yml`](src/main/resources/application-cloud.yml) + [`application-prod.yml`](src/main/resources/application-prod.yml). Full provisioning steps for Render + Neon PostgreSQL (`pgvector`) + optional Upstash Kafka are detailed in [`docs/FREE_TIER_DEPLOYMENT.md`](docs/FREE_TIER_DEPLOYMENT.md).

| Environment Variable | Profile Behavior / Default | Purpose |
| :--- | :--- | :--- |
| `SPRING_PROFILES_ACTIVE` | `cloud` (dev token/seed endpoints disabled in `cloud`, `prod`, or unset profiles) | Selects 512 MB Neon/Render cloud tuning (`dev` routes only enabled for `local`/`dev`/`test`) |
| `SPRING_DATASOURCE_URL` | Neon PostgreSQL JDBC URL (`sslmode=require`) | Primary transactional & `pgvector` store (HikariCP pool capped at `5`) |
| `SPRING_DATASOURCE_USERNAME` | PostgreSQL role username | Database authentication |
| `SPRING_DATASOURCE_PASSWORD` | PostgreSQL role password | Database authentication |
| `JWT_SECRET` / `LEDGERGUARD_SECURITY_JWT_SECRET` | **Required >= 32 bytes** (fails closed on startup if blank/weak/placeholder) | HMAC-SHA256 JWT signing & verification key |
| `AUDIT_HMAC_SECRET` / `LEDGERGUARD_AUDIT_HMAC_SECRET` | Optional (falls back to `JWT_SECRET`; >= 32 bytes fail-closed in `prod`/`cloud`) | Keyed HMAC-SHA256 digest secret for `audit_chain_events` |
| `LEDGERGUARD_API_RATE_LIMIT_PER_MINUTE` | `300` | Per-principal / per-IP request cap across `/api/v1/**` |
| `CORS_ALLOWED_ORIGINS` | Empty (`""`, opt-in only) | Comma-separated origin patterns allowed cross-origin (exposes `X-Correlation-Id`) |
| `KAFKA_ENABLED` | `false` in `cloud` | Uses PostgreSQL-only `InMemoryOutboxTransport` + Admin DLQ replay when `false` |
| `GEMINI_API_KEY` | Optional (`spring.ai.model.chat=none` by default) | Enables optional external LLM triage when paired with `LEDGERGUARD_TRIAGE_AI_ENABLED=true` |
| `PORT` | `8080` | Dynamic HTTP bind port injected by Render/container runtime |

---

## Security, Contributing & License

- **Security Policy & Threat Model:** [`SECURITY.md`](SECURITY.md)
- **Contributing Guide & PR Checklist:** [`CONTRIBUTING.md`](CONTRIBUTING.md) & [`.github/PULL_REQUEST_TEMPLATE.md`](.github/PULL_REQUEST_TEMPLATE.md)
- **Interactive Demo Runbook:** [`docs/DEMO_RUNBOOK.md`](docs/DEMO_RUNBOOK.md)
- **CI Pipeline:** [`.github/workflows/ci.yml`](.github/workflows/ci.yml)
- **License:** [`LICENSE`](LICENSE) (MIT License)
