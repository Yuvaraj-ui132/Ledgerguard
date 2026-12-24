<a id="readme-top"></a>

<!-- PROJECT SHIELDS -->
<div align="center">

[![LedgerGuard CI][ci-shield]][ci-url]
[![Java 21][java-shield]][java-url]
[![Spring Boot 4.2.0][spring-shield]][spring-url]
[![PostgreSQL 16 + pgvector][postgres-shield]][postgres-url]
[![Tag v1.0.1][release-shield]][release-url]
[![MIT License][license-shield]][license-url]

</div>

<!-- PROJECT HEADER -->
<br />
<div align="center">
  <h1 align="center">LedgerGuard</h1>

  <p align="center">
    Idempotent double-entry payment ledger, 3-pass settlement reconciliation engine, and guardrailed AI break-triage service.
    <br />
    <a href="./docs/ARCHITECTURE.md"><strong>Explore the docs »</strong></a>
    <br />
    <br />
    <a href="#system-architecture--module-boundaries">Architecture</a>
    &middot;
    <a href="https://github.com/Yuvaraj-ui132/Ledgerguard/issues/new">Report Bug</a>
    &middot;
    <a href="https://github.com/Yuvaraj-ui132/Ledgerguard/issues/new">Request Feature</a>
  </p>
</div>

> **Disclaimer:** A reference payments ledger for learning and demonstration. Not independently audited. Do not use it with real money without your own security review.

<!-- TABLE OF CONTENTS -->
<details>
  <summary>Table of Contents</summary>
  <ol>
    <li>
      <a href="#about-the-project">About The Project</a>
      <ul>
        <li><a href="#system-architecture--module-boundaries">System Architecture &amp; Module Boundaries</a></li>
        <li><a href="#core-financial--security-invariants">Core Financial &amp; Security Invariants</a></li>
        <li><a href="#built-with">Built With</a></li>
      </ul>
    </li>
    <li>
      <a href="#getting-started">Getting Started</a>
      <ul>
        <li><a href="#prerequisites">Prerequisites</a></li>
        <li><a href="#installation">Installation</a></li>
        <li><a href="#run-as-a-service">Run as a Service</a></li>
        <li><a href="#cloud-deployment-cloud-profile">Cloud Deployment</a></li>
      </ul>
    </li>
    <li>
      <a href="#usage--verification">Usage &amp; Verification</a>
      <ul>
        <li><a href="#automated-verification-suites">Automated Verification Suites</a></li>
        <li><a href="#api-surface--operations-console">API Surface &amp; Operations Console</a></li>
        <li><a href="#known-limitations">Known Limitations</a></li>
      </ul>
    </li>
    <li><a href="#roadmap">Roadmap</a></li>
    <li><a href="#contributing">Contributing</a></li>
    <li><a href="#security">Security</a></li>
    <li><a href="#license">License</a></li>
    <li><a href="#contact">Contact</a></li>
  </ol>
</details>

<!-- ABOUT THE PROJECT -->
## About The Project

**LedgerGuard** enforces zero-sum double-entry accounting invariants directly at the PostgreSQL storage boundary while confining LLM-assisted settlement break triage behind deterministic policy guardrails and Four-Eyes Maker-Checker sign-off. It is structured as **8 strictly encapsulated Spring Modulith `2.2.0` bounded contexts** under `com.ledgerguard`: entities and repositories stay package-private inside each module, and cross-module integration occurs exclusively through public facade interfaces and immutable DTO records verified by `ApplicationModules.verify()` (`ModularityTests`).

### System Architecture & Module Boundaries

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
        TRI["triage (PII-Redacted Tools + pgvector RAG + Guardrails)"]
        APP["approval (Four-Eyes Maker-Checker + SENIOR_CHECKER Gate)"]
        AUD["audit (Keyed HMAC-SHA256 Chain + Paged Integrity Walk)"]
        SHR["shared (OPEN Kernel: Security, RateLimit, ProblemDetail, Metrics)"]
    end

    PG[("PostgreSQL 16 + pgvector\n(Triggers, Advisory Locks, HNSW)")]
    KFK[("Apache Kafka\n(Optional in cloud profile)")]
    AI["Spring AI 2.1 / Deterministic Fallback"]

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
| `shared` | `OPEN` kernel: constant-time HMAC-SHA256 JWT validation with strict `iss` claim enforcement, fail-closed distinct secret checks, strict CSP (`script-src 'self'`), `ApiRateLimitFilter` (`300 req/min`), opt-in CORS & `dev-auth-enabled`, `CorrelationIdFilter`, RFC 9457 `GlobalExceptionHandler`, `LedgerGuardMetrics`, profile-gated `OpenApiConfig` | — |
| `ledger` | Chart of accounts (`allowOverdraft=true` restricted to `ADMIN`), single-currency `POSTED` & contra-entry `REVERSAL` journals (`<= 100` postings, `<= 2,000`-char description), canonical ascending UUID row locking, authenticated two-step reversal workflow (`journal_reversal_requests` `V15`: approve with `approver != requester != original creator`, `> ₹5,000` `SENIOR_CHECKER`/`ADMIN` gate, or reject to unlock pending slots) + `JournalReversedEvent`, payment account-type allowlists (`DEBIT`: `ASSET` only, `CREDIT`: `LIABILITY`/`REVENUE`), `V13` immutable triggers & [`scripts/dedupe-case-references.sql`](scripts/dedupe-case-references.sql), `EQUITY` schema (`V14`), trial balance snapshot SPI | `V1`, `V2`, `V6`, `V8`, `V10`, `V11`, `V13`, `V14`, `V15` |
| `ingestion` | Idempotent `/api/v1/accounts` (`OPS_MAKER`/`OPS_CHECKER`/`ADMIN`; `allowOverdraft=true` `ADMIN` only), `/journals` (`EntryType.PAYMENT` only; direct `FEE`/`SETTLEMENT`/`ADJUSTMENT`/`REVERSAL` blocked; `ADJ-`/`REV-` prefixes reserved), two-step `/journals/{id}/reversal-requests` + `/reversal-requests/{requestId}/approve` & `/reject` (direct single-call `/reverse` disabled `422`), `/payments` with SHA-256 canonical payload locking (`201` replay / `409` drift), dev sandbox seeder (`SUSPENSE-CLEARING` + demo CSV) | `V1`, `V14`, `V15` |
| `outbox` | `Propagation.MANDATORY` domain event persistence, `FOR UPDATE SKIP LOCKED` relay (`OutboxRelayWorker` driven by conditional `OutboxRelayScheduler`, `InMemoryOutboxTransport` / `KafkaOutboxTransport`), summary-only `BatchCompletedOutboxEvent` payloads, idempotent inbox consumer, poison-pill isolation, `ADMIN` DLQ replay | `V1`, `V7`, `V10` |
| `reconciliation` | Settlement CSV/JSON batch ingestion (`file_sha256` dedup, strict `allowed-providers` normalization & `422` validation, `5,000`-row CSV / `1,000`-item JSON caps, `2,000`-char narration cap, formula-injection guard, `V12` single-claim uniqueness, open `DUPLICATE_SETTLEMENT` copies never block original breaks, explicit `dismiss-duplicate`, automatic settlement reopening + `OPEN` break creation on `JournalReversedEvent`), `200 bps + 200p` Pass 2 matcher, `RECONCILIATION_BATCH_UPLOADED`, `RECONCILIATION_BREAK_DISMISSED` & `RECONCILIATION_BREAK_REOPENED` audit events | `V3`, `V10`, `V12` |
| `triage` | PII redaction across prompts, `@Tool` methods, & `pgvector` (`PiiRedactor`: email, UPI w/ punctuation/hyphens, case-insensitive PAN, Aadhaar, Amex/10–19-digit cards + `TriageInvestigationTools`), explicit `clearing-account-code` (`DEMO_SETTLEMENT_CLEARING`), `fee-account-code` (`DEMO_GATEWAY_FEE_EXPENSE`), & `suspense-account-code` (`SUSPENSE-CLEARING`) with safe manual escalation if missing, HNSW cosine memory, currency & policy guardrails (`WRITE_OFF_VARIANCE` blocked; configured debit/credit account allowlist per action) | `V4`, `V9` |
| `approval` | Maker submission, Checker decision (`SENIOR_CHECKER` required for `REQUIRES_SENIOR_APPROVAL`), Four-Eyes segregation of duties (`422` self-approval, cross-currency break vs account guard, & duplicate-settlement blocking), atomic governed `ADJUSTMENT` journal posting, automatic `SUPERSEDED` transition (`V16`) + precedent invalidation + break reopening on `JournalReversedEvent`, closed-loop RAG indexing | `V4`, `V10`, `V16` |
| `audit` | Append-only keyed **HMAC-SHA256** `audit_chain_events` protected against `UPDATE`/`DELETE`/`TRUNCATE` (`V11`), constant-memory paged integrity verification (`500` rows/page + `EntityManager.clear()` + short-TTL cached summary), live accounting equation summary | `V5`, `V11` |

- **End-to-End Architecture & Sequence Diagrams:** [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- **Architecture Decision Records (`ADR-0001` – `ADR-0005`):** [`docs/adr/README.md`](docs/adr/README.md)
- **AI Guardrail & Red-Team Benchmark (`25/25`):** [`docs/AI_EVAL_SCORECARD.md`](docs/AI_EVAL_SCORECARD.md)
- **External Integration Contract:** [`docs/INTEGRATION.md`](docs/INTEGRATION.md)

### Core Financial & Security Invariants

1. **Integer Paise, Single-Currency & DB Immutability Triggers (`V1`, `V2`, `V11`, `V13`, `V14`):** All monetary values are stored and calculated exclusively in integer minor units (`BIGINT` paise, zero floating-point types in financial paths). Deferred constraint triggers verify both `SUM(DEBIT) == SUM(CREDIT)` (`trg_enforce_journal_entry_balance`) and strict currency consistency (`trg_enforce_journal_currency_consistency`), `V13` blocks `journal_postings` mutation/truncation and restricts `journal_entries` updates to `POSTED -> REVERSED` (use [`scripts/dedupe-case-references.sql`](scripts/dedupe-case-references.sql) beforehand on legacy pre-V13 databases), and `V14` adds `AccountType.EQUITY` check support.
2. **Deadlock-Free Concurrency, Role Boundaries, Payment Allowlists & Two-Step Reversal Governance (`V6`, `V8`, `V15`):** Multi-account journal postings acquire `PESSIMISTIC_WRITE` row locks sorted in canonical ascending `UUID` order (verified deadlock-free under 100 concurrent threads in `ConcurrentDeadlockStressIT`). Direct `FEE`, `SETTLEMENT`, `ADJUSTMENT`, and `REVERSAL` ingestion is blocked on `POST /api/v1/journals` even for `ADMIN` (`422`); external `ADJ-`/`REV-` prefixes are rejected (`422`); `PAYMENT` entries enforce strict allowlists across **all** roles (`DEBIT`: `ASSET` only; `CREDIT`: `LIABILITY`/`REVENUE` only); and **all** journal reversals enforce an authenticated two-step workflow (`approver != requester != originalCreator` with direct `/journals/{id}/reverse` disabled at `422`).
3. **SHA-256 Payload-Bound `Idempotency-Key`:** State-mutating ingestion routes canonicalize JSON requests into a deterministic SHA-256 digest and lock the key row (`INSERT ... ON CONFLICT DO NOTHING` + `SELECT ... FOR UPDATE`), returning the cached `201` response on identical retries or `409 Conflict` on payload drift.
4. **Transactional Outbox (`SKIP LOCKED`), Summary-Only Batch Events & DLQ Recovery (`V1`, `V7`):** Domain events commit atomically with ledger/reconciliation mutations, relay asynchronously in batches of 50 (`BatchCompletedOutboxEvent` emits summary IDs, status, and counts only), deduplicate consumers via `processed_inbox_events`, and isolate exhausted failures (`DEAD_LETTER`) for audited `ADMIN` replay.
5. **3-Pass Settlement Reconciliation, Conservative Tolerance & Injection Defense (`V3`, `V12`, `SettlementCsvParser`):** Matches settlement batches sequentially across exact reference (`1.0000`), conservative gateway MDR tolerance (`0.9500`, `200` bps + `200` paise / `2% + ₹2.00`), and exact delimited token/amount narration (`0.8500`) — requiring matching currency across all passes (`V12` partial unique index prevents concurrent journal double-claims). Rejects `> 5,000` CSV rows, `> 1,000` JSON items, `> 2MB` multipart uploads, and spreadsheet formula prefixes (`=`, `+`, `@`, `\t`, `\r`).
6. **pgvector RAG with PII Redaction & Deterministic Guardrails (`V4`, `V9`):** `PiiRedactor` masks emails, UPI handles/VPAs, case-insensitive PANs, Indian phone numbers, 15-digit Amex cards, formatted 12-digit Aadhaar numbers, and 10–19 digit/formatted card & account numbers across prompts, `SpringAiTriageModelClient`, embeddings, persistence, and all 4 `@Tool` methods in `TriageInvestigationTools`. `TriagePolicyGuardrailService` enforces read-only AI proposals gated by a `0.7000` confidence floor, variance cap, active currency-matched & per-action configured debit/credit account allowlist (`WRITE_OFF_VARIANCE` blocked), ₹5,000 `SENIOR_CHECKER` threshold, and non-blank rationale (`25/25` golden & red-team eval containment in `TriageRedTeamEvalIT` using mocked/spied `TriageModelClient`).
7. **Four-Eyes Governance, CSP-Hardened UI, Distinct Fail-Closed Secrets & Keyed HMAC Audit (`V5`, `V11`):** Enforces Maker-Checker separation (`422`) and `SENIOR_CHECKER` escalation (`403`), requires explicit opt-in `dev-auth-enabled=true` on top of `@Profile({"local", "dev", "test"})`, fails closed outside `local`/`dev`/`test` whenever JWT or audit HMAC secrets are missing/placeholder/`<32B`/identical, disables public Swagger UI outside `local`/`dev`/`test`, enforces `ApiRateLimitFilter` (`429`), eliminates inline `on*` handlers (`data-*` + `addEventListener` + strict `Content-Security-Policy` + self-hosted `console.css`), binds Compose ports to `127.0.0.1`, and seals mutations in a keyed **HMAC-SHA256** audit chain (`500`-row paged walk, `BEFORE UPDATE OR DELETE OR TRUNCATE`).

<p align="right">(<a href="#readme-top">back to top</a>)</p>

### Built With

[![Java][java-shield]][java-url] [![Spring Boot][spring-shield]][spring-url] [![Spring Modulith][modulith-shield]][modulith-url] [![Spring AI][springai-shield]][springai-url] [![PostgreSQL][postgres-shield]][postgres-url] [![Kafka][kafka-shield]][kafka-url] [![Docker][docker-shield]][docker-url]

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- GETTING STARTED -->
## Getting Started

### Prerequisites

* **Java 21 (LTS)** & **Maven 3.9+**
* **Docker & Docker Compose v2** (for full-stack container startup and Testcontainers `*IT` integration suites)
* **Node.js 20+** (for static UI script verification)

### Installation

Starts **`pgvector/pgvector:pg16`**, **Apache Kafka `3.8.1` (KRaft mode)**, and the non-root multi-stage LedgerGuard container (host ports bound strictly to `127.0.0.1`):

```sh
cp .env.example .env
docker compose up --build
```

> **Note:** Run `docker compose down -v` (or `flyway repair`) if upgrading an existing local `V13` dev volume.

- **Operations & Audit Command Center UI:** `http://localhost:8080/`
- **Interactive Swagger UI (OpenAPI 3 + `bearerAuth`):** `http://localhost:8080/swagger-ui.html`
- **Actuator Health Probe:** `http://localhost:8080/actuator/health`

### Run as a Service

Consume a released LedgerGuard image from GitHub Container Registry (see [`docs/INTEGRATION.md`](docs/INTEGRATION.md) for the full API, auth, and outbox contract):

```sh
docker run -d --name ledgerguard \
  -p 8080:8080 \
  -e SPRING_PROFILES_ACTIVE=cloud \
  -e SPRING_DATASOURCE_URL \
  -e SPRING_DATASOURCE_USERNAME \
  -e SPRING_DATASOURCE_PASSWORD \
  -e JWT_SECRET \
  -e AUDIT_HMAC_SECRET \
  -e LEDGERGUARD_SECURITY_JWT_ISSUER \
  -e KAFKA_ENABLED \
  -e SPRING_KAFKA_BOOTSTRAP_SERVERS \
  -e LEDGERGUARD_OUTBOX_TOPIC \
  ghcr.io/yuvaraj-ui132/ledgerguard:<version>
```

**Memory & `JAVA_OPTS`:** The image defaults to `-XX:+UseContainerSupport -Xmx320m -Xms128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=192m -Djava.security.egd=file:/dev/./urandom`. Measured after running the Rayspay ledger contract smoke test: `118.48 MiB` Metaspace used, `64.73 MiB` heap used, and `389.1 MiB` container memory (`docker stats`, `408.66 MiB` `VmRSS`), fitting within a `512 MB` container. To tune heap or metaspace for your host, pass `-e JAVA_OPTS="..."` to `docker run`.

### Cloud Deployment (`cloud` Profile)

Ships with a multi-stage [`Dockerfile`](Dockerfile) tuned for `512 MB` containers, a Render blueprint ([`render.yaml`](render.yaml)), and [`application-cloud.yml`](src/main/resources/application-cloud.yml) + [`application-prod.yml`](src/main/resources/application-prod.yml). See [`docs/FREE_TIER_DEPLOYMENT.md`](docs/FREE_TIER_DEPLOYMENT.md).

| Environment Variable | Profile Behavior / Default | Purpose |
| :--- | :--- | :--- |
| `SPRING_PROFILES_ACTIVE` | `cloud` (dev token/seed endpoints disabled in `cloud`, `prod`, or unset profiles) | Selects 512 MB Neon/Render cloud tuning |
| `SPRING_DATASOURCE_URL` | Neon PostgreSQL JDBC URL (`sslmode=require`) | Primary transactional & `pgvector` store (HikariCP pool capped at `5`) |
| `SPRING_DATASOURCE_USERNAME` | PostgreSQL role username | Database authentication |
| `SPRING_DATASOURCE_PASSWORD` | PostgreSQL role password | Database authentication |
| `JWT_SECRET` / `LEDGERGUARD_SECURITY_JWT_SECRET` | **Required >= 32 bytes** (no default in base `application.yml`; fail-closed outside `local`/`dev`/`test`) | HMAC-SHA256 JWT signing & verification key |
| `AUDIT_HMAC_SECRET` / `LEDGERGUARD_AUDIT_HMAC_SECRET` | **Required >= 32 bytes & distinct from `JWT_SECRET`** | Keyed HMAC-SHA256 digest secret for `audit_chain_events` |
| `LEDGERGUARD_DEV_AUTH_ENABLED` | `false` (`true` only in `application-test.yml`) | Explicit opt-in gate for `POST /api/v1/dev/token` in `local`/`dev`/`test` |
| `LEDGERGUARD_API_RATE_LIMIT_PER_MINUTE` | `300` | Per-principal / per-IP request cap across `/api/v1/**` |
| `CORS_ALLOWED_ORIGINS` | Empty (`""`, opt-in only) | Comma-separated origin patterns allowed cross-origin |
| `KAFKA_ENABLED` | `false` in `cloud` | Uses PostgreSQL-only `InMemoryOutboxTransport` + Admin DLQ replay when `false` |
| `GEMINI_API_KEY` | Optional (`spring.ai.model.chat=none` by default) | Enables optional external LLM triage when paired with `LEDGERGUARD_TRIAGE_AI_ENABLED=true` |
| `PORT` | `8080` | Dynamic HTTP bind port injected by Render/container runtime |

> **Upgrading Legacy Databases (Pre-V13):** Run [`scripts/dedupe-case-references.sql`](scripts/dedupe-case-references.sql) once before applying `V13__harden_ledger_immutability_and_reference_uniqueness.sql` against databases created before `V13`.

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- USAGE & VERIFICATION -->
## Usage & Verification

### Automated Verification Suites

**Fast non-Docker suite** (**142 tests across 41 `*Test`/`*Tests` classes** — Spring Modulith boundary verification, CSP-hardened console verification, strict JWT `iss` validation & distinct fail-closed secrets, `allowOverdraft=true` `ADMIN` guard, `PAYMENT`-only journal allowlists, two-step reversal governance, summary-only outbox batch payloads, reconciliation tolerance/currency/`V13`–`V16` boundaries, PII redaction & AI guardrails, rate limiting, and E2E lifecycle regression):

```sh
mvn test "-Dtest=*Test,*Tests" -B
node --check src/main/resources/static/js/console.js
```

**Full integration suite (requires Docker)** — verified green in CI run [`50236345667`](https://github.com/Yuvaraj-ui132/Ledgerguard/actions/runs/50236345667) on `main` (`1ac34cc`): **`161` tests passed across `52` test classes** (`0` failed, `0` skipped), adding all **11 Testcontainers `*IT` suites** / **19 integration tests** covering Flyway `V1`–`V16`, PostgreSQL triggers, `pgvector` HNSW similarity, Kafka KRaft delivery/DLQ replay, 100-thread concurrency, 25-case AI evals (`docs/AI_EVAL_SCORECARD.md`), and HMAC-SHA256 tamper/truncate protection:

```sh
mvn test -B
```

### API Surface & Operations Console

LedgerGuard embeds a zero-build, zero-CDN 4-tab **Operations & Audit Command Center** at `/` (self-hosted CSS in `/css/console.css`, zero inline `on*` handlers, strict CSP) alongside profile-gated OpenAPI docs (`/v3/api-docs`, `/swagger-ui.html` enabled only in `local`/`dev`/`test`). Interactive demo instructions: [`docs/DEMO_RUNBOOK.md`](docs/DEMO_RUNBOOK.md).

| Method | Endpoint | Allowed JWT Roles | Purpose |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/accounts` | `OPS_MAKER`, `OPS_CHECKER`, `ADMIN` | Create ledger account (`403` for `INGESTION`) |
| `GET` | `/api/v1/accounts`, `.../accounts/{id}` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Paginated accounts & live paise balances |
| `POST` | `/api/v1/payments` | `INGESTION`, `ADMIN` | Idempotent 2-leg single-currency `PAYMENT` capture (`Idempotency-Key`) |
| `POST` | `/api/v1/journals` | `INGESTION`, `ADMIN` (`EntryType.PAYMENT` only; `DEBIT`: `ASSET`, `CREDIT`: `LIABILITY`/`REVENUE`) | Idempotent balanced single-currency payment journal post (`422` on non-`PAYMENT` or invalid account types) |
| `POST` | `/api/v1/journals/{journalId}/reversal-requests` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `ADMIN` | Request authenticated two-step journal reversal (direct `/reverse` disabled `422`) |
| `POST` | `/api/v1/reversal-requests/{requestId}/approve` | `OPS_CHECKER`, `SENIOR_CHECKER`, `ADMIN` | Approve & post contra-entry reversal (`422` unless `approver != requester != originalCreator`) |
| `POST` | `/api/v1/reversal-requests/{requestId}/reject` | `OPS_CHECKER`, `SENIOR_CHECKER`, `ADMIN` | Reject pending reversal request |
| `GET` | `/api/v1/journals`, `/api/v1/reversal-requests` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN` (`/journals`: +`INGESTION`) | Paginated ledger journal entries, legs & reversal requests |
| `POST` | `/api/v1/reconciliation/batches/upload`, `/batches` | `OPS_MAKER`, `ADMIN` | Upload CSV (`<= 5,000` rows) or JSON (`<= 1,000` items) batch (3-pass matcher + audit event) |
| `POST` | `/api/v1/reconciliation/breaks/{breakId}/dismiss-duplicate` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `ADMIN` | Transition a `DUPLICATE_SETTLEMENT` break to `DISMISSED` |
| `GET` | `/api/v1/reconciliation/batches`, `/breaks` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN`, `INGESTION` | Query settlement batches & filter reconciliation breaks |
| `POST` | `/api/v1/triage/breaks/{breakId}` | `OPS_MAKER`, `ADMIN` | Execute PII-redacted `pgvector` RAG triage + policy guardrails |
| `POST` | `/api/v1/approvals` | `OPS_MAKER`, `ADMIN` | Queue validated proposal for Checker review (`PENDING_CHECKER`) |
| `POST` | `/api/v1/approvals/{approvalId}/decision` | `OPS_CHECKER`, `SENIOR_CHECKER` (for `REQUIRES_SENIOR_APPROVAL`), `ADMIN` | Independent Checker `APPROVE` (atomic posting) or `REJECT` |
| `GET` | `/api/v1/approvals` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN` | Paginated Four-Eyes approval queue |
| `GET` | `/api/v1/audit/events`, `/verify-integrity`, `/summary` | `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN` | Audit HMAC hash-chain inspection, paged verification & trial balance |
| `GET` / `POST` | `/api/v1/outbox/dead-letters/**` | `ADMIN` | Inspect & replay `DEAD_LETTER` outbox events |
| `GET` | `/actuator/health`, `/actuator/prometheus` | Public (`health`) / `ADMIN`, `AUDITOR` (`prometheus`, `metrics`) | Liveness probe & Prometheus domain counters (`ledgerguard.*`) |
| `POST` | `/api/v1/dev/token`, `/api/v1/dev/seed-demo` | Public ONLY under `@Profile({"local", "dev", "test"})` + `dev-auth-enabled=true` (`/token`) | Sandbox JWT minting & idempotent demo seeding |

### Known Limitations

- **Direct DB Write Rights & Table-Owner Trigger Bypass:** (a) Any role with the application's `INSERT`/`UPDATE` rights can insert extra balanced `journal_postings` rows into an existing journal or change `accounts.balance_paise` directly; (b) a table owner or superuser can disable triggers. Running under a non-owner runtime role helps with (b), not (a).
- **LLM Call Runs Inside a Database Transaction:** `TriageService.triageBreak(...)` is `@Transactional`, so `TriageModelClient.proposeResolution(...)` executes while holding an open transaction and HikariCP connection.
- **Unbounded Approval Comments:** `makerComment` and `checkerComment` (`V4` `TEXT` columns) currently have no length limit (unlike `description` and `rawNarration`, capped at `2,000` chars).
- **Not Load Tested:** `ConcurrentDeadlockStressIT` tests 100 concurrent threads for deadlock safety and balance integrity, not sustained HTTP/DB throughput or tail latency.
- **Single-Tenant Bearer JWT Auth:** Uses symmetric HMAC-SHA256 JWT tokens rather than an external OIDC/SAML IdP with MFA or distributed revocation.
- **Per-Instance Rate Limiting & Global Idempotency Namespace:** `ApiRateLimitFilter` uses per-node token buckets; `Idempotency-Key` values share a global namespace across principals.
- **Audit Chain Tail Truncation Visibility:** Keyed HMAC-SHA256 chaining plus `V11` triggers detect mid-chain modifications, deletions, and gaps; detecting full tail-row deletion across compromised DB backups requires external WORM/append-only log shipping.
- **Governed Journal Ingestion & Reversal Separation:** Direct non-payment entry types (`ADJUSTMENT`, `FEE`, `SETTLEMENT`, `REVERSAL`) are blocked (`422`) on `/api/v1/journals` even for `ADMIN` (documented in [`SECURITY.md`](SECURITY.md)).

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- ROADMAP -->
## Roadmap

- [x] 8-module Spring Modulith `2.2.0` architecture + 5 ADRs (`docs/adr/`)
- [x] Append-only immutability triggers (`V13`), two-step reversal workflow (`V15`), and `V16` `SUPERSEDED` transitions
- [x] PII-redacted `pgvector` RAG triage with `25/25` red-team eval scorecard (`docs/AI_EVAL_SCORECARD.md`)
- [x] `512 MB` container tuning (`MaxMetaspaceSize=192m`, measured `389.1 MiB` via `docker stats`)
- [ ] Add `codeql.yml`, `.github/dependabot.yml`, `.github/CODEOWNERS`, and `CODE_OF_CONDUCT.md`
- [ ] Publish GitHub Release notes for tag `v1.0.1`
- [ ] Move LLM triage call outside `@Transactional` DB connection scope
- [ ] Bound `makerComment` / `checkerComment` field lengths

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- CONTRIBUTING -->
## Contributing

See [`CONTRIBUTING.md`](CONTRIBUTING.md) and [`.github/PULL_REQUEST_TEMPLATE.md`](.github/PULL_REQUEST_TEMPLATE.md).

## Security

See [`SECURITY.md`](SECURITY.md) for the threat model and vulnerability disclosure policy.

## License

Distributed under the MIT License. See [`LICENSE`](LICENSE) for details.

## Contact

Yuvaraj Murkunde · [GitHub][github-profile] · [yuvarajbmbm@gmail.com](mailto:yuvarajbmbm@gmail.com)

Project Link: [https://github.com/Yuvaraj-ui132/Ledgerguard](https://github.com/Yuvaraj-ui132/Ledgerguard)

CI Pipeline: [`.github/workflows/ci.yml`](.github/workflows/ci.yml)

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- MARKDOWN LINKS & IMAGES -->
[ci-shield]: https://github.com/Yuvaraj-ui132/Ledgerguard/actions/workflows/ci.yml/badge.svg
[ci-url]: https://github.com/Yuvaraj-ui132/Ledgerguard/actions/workflows/ci.yml
[java-shield]: https://img.shields.io/badge/Java-21-ED8B00?style=flat-square&logo=openjdk&logoColor=white
[java-url]: https://openjdk.org/
[spring-shield]: https://img.shields.io/badge/Spring_Boot-4.2.0-6DB33F?style=flat-square&logo=springboot&logoColor=white
[spring-url]: https://spring.io/projects/spring-boot
[modulith-shield]: https://img.shields.io/badge/Spring_Modulith-2.2.0-6DB33F?style=flat-square&logo=spring&logoColor=white
[modulith-url]: https://spring.io/projects/spring-modulith
[springai-shield]: https://img.shields.io/badge/Spring_AI-2.1.0-6DB33F?style=flat-square&logo=spring&logoColor=white
[springai-url]: https://spring.io/projects/spring-ai
[postgres-shield]: https://img.shields.io/badge/PostgreSQL_16-%2B_pgvector-4169E1?style=flat-square&logo=postgresql&logoColor=white
[postgres-url]: https://www.postgresql.org/
[kafka-shield]: https://img.shields.io/badge/Kafka-3.8.1_KRaft-231F20?style=flat-square&logo=apachekafka&logoColor=white
[kafka-url]: https://kafka.apache.org/
[docker-shield]: https://img.shields.io/badge/Docker-Compose-2496ED?style=flat-square&logo=docker&logoColor=white
[docker-url]: https://www.docker.com/
[release-shield]: https://img.shields.io/badge/tag-v1.0.1-7c3aed?style=flat-square
[release-url]: https://github.com/Yuvaraj-ui132/Ledgerguard/releases/tag/v1.0.1
[license-shield]: https://img.shields.io/badge/License-MIT-blue?style=flat-square
[license-url]: LICENSE
[github-profile]: https://github.com/Yuvaraj-ui132
