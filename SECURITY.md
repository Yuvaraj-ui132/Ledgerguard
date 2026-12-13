# Security Policy

## Supported Versions

| Version / Branch | Security Fixes |
| :--- | :--- |
| `main` (`0.1.x`) | Supported |
| `< 0.1.0` | Unsupported |

---

## Reporting a Vulnerability

**Please do NOT open a public GitHub issue for security vulnerabilities.**

If you discover a security flaw (authentication/RBAC bypass, ledger invariant bypass, CSV/payload injection, audit chain tampering, PII exposure, or secret leakage), report it privately:
- **Email:** `yuvarajbmbm@gmail.com` with subject `[SECURITY] LedgerGuard: <short summary>`
- **GitHub:** Open a private report via the repository **Security Advisories** tab if enabled.

Please include:
1. Clear reproduction steps or a minimal proof-of-concept request/payload.
2. Affected module/endpoint and potential impact.
3. Any suggested remediation.

You can expect an initial acknowledgment within **48 hours** and coordinated disclosure once a fix is verified and merged.

---

## Security & Financial Integrity Threat Model

LedgerGuard enforces defense-in-depth at both the Spring Security / Java domain layer and PostgreSQL storage layer:

1. **Fail-Closed Authentication, Rate Limiting, Strict CSP & Opt-In CORS (`SecurityConfig`, `JwtTokenService`, `ApiRateLimitFilter`):**
   - Stateless HMAC-SHA256 JWT validation using constant-time signature comparison, issuer validation, and expiration checks (`401`/`403` rendered via RFC 9457 `ProblemDetail` + `correlationId`).
   - Startup fails closed (`IllegalStateException`) in `prod` and `cloud` profiles if `ledgerguard.security.jwt-secret` or `ledgerguard.security.audit-hmac-secret` is blank, shorter than 32 bytes, matches a known dev/placeholder secret, or if `jwt-secret` equals `audit-hmac-secret`.
   - `POST /api/v1/dev/**` endpoints and demo seeders are active **only** under `@Profile({"local", "dev", "test"})` and require explicit `ledgerguard.security.dev-auth-enabled=true` (`cloud`, `prod`, and unset profiles leave dev routes completely unregistered and unpermitted).
   - OpenAPI / Swagger UI (`springdoc.api-docs.enabled`, `springdoc.swagger-ui.enabled`) is disabled by default in `application.yml` and enabled only in `local`, `dev`, and `test` profiles.
   - `ApiRateLimitFilter` applies per-principal / per-client-IP token-bucket throttling across `/api/v1/**` (`ledgerguard.security.api-rate-limit-per-minute`, default `300`), returning HTTP `429 Too Many Requests` (`application/problem+json` with `Retry-After`).
   - `CORS_ALLOWED_ORIGINS` defaults to empty/opt-in in `application-cloud.yml` (`*` wildcard disabled by default).
   - Security headers enforce strict `Content-Security-Policy` (`default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'`), `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, and `Referrer-Policy: no-referrer`. The Ops Console uses `data-*` event delegation + `escapeHtml(...)` with zero inline `onclick` handlers and self-hosted styles (`console.css`), and `docker-compose.yml` binds host ports strictly to `127.0.0.1`.

2. **Double-Entry Zero-Sum, Single-Currency, Immutability & RBAC Invariants (`V1`, `V2`, `V6`, `V8`, `V11`, `V13`, `V14`):**
   - Monetary amounts are stored exclusively as integer `BIGINT` paise (`amount_paise > 0`), verified at commit by deferred PostgreSQL constraint trigger `trg_enforce_journal_entry_balance` (`SUM(DEBIT) == SUM(CREDIT)`).
   - Flyway `V11` + `LedgerService` enforce strict single-currency journals (`journal_entries.currency` & `journal_postings.currency`, verified by deferred constraint trigger `trg_enforce_journal_currency_consistency` and Java domain `422` validation).
   - Flyway `V13` keeps its original immutable `ec2858b` checksum (`prevent_journal_postings_mutation` blocks `UPDATE`/`DELETE`/`TRUNCATE` on `journal_postings`; `prevent_journal_entries_mutation` and `prevent_journal_entries_truncate` restrict `journal_entries` updates strictly to `POSTED -> REVERSED` without altering immutable columns; `uq_journal_entries_reference_id_lower` enforces case-insensitive reference uniqueness). Legacy pre-V13 schemas should run [`scripts/dedupe-case-references.sql`](scripts/dedupe-case-references.sql) once prior to applying `V13`.
   - Flyway `V14` expands `accounts.account_type` to include `'EQUITY'` and runs idempotent pre-index case-colliding `reference_id` disambiguation (`ROW_NUMBER() OVER (PARTITION BY LOWER(reference_id) ...)`) alongside `CREATE UNIQUE INDEX IF NOT EXISTS uq_journal_entries_reference_id_lower`. Running the application as a non-owner runtime DB role helps prevent disabling triggers, though it does not stop direct `INSERT`/`UPDATE` abuse by roles that hold the app's write grants.
   - Account row locks are acquired in canonical ascending UUID order (`ORDER BY id ASC`) to prevent AB-BA deadlocks.
   - `INGESTION` principals can read `/api/v1/accounts/**`, `/api/v1/journals/**`, and `/api/v1/reconciliation/**` and submit `EntryType.PAYMENT` captures (`POST /api/v1/payments` or `/api/v1/journals`), while `POST /api/v1/accounts` is restricted to `OPS_MAKER`, `OPS_CHECKER`, and `ADMIN` (`403` for `INGESTION`). `POST /api/v1/journals` strictly enforces `EntryType.PAYMENT` for **all** callers including `ADMIN` (`422 BusinessRuleViolationException` on `ADJUSTMENT`, `REVERSAL`, `SETTLEMENT`, `FEE`) and blocks reserved `ADJ-`/`REV-` external prefixes (`422`). Across **all** roles (including `ADMIN`), `PAYMENT` debit postings may only target `ASSET` accounts, and `PAYMENT` credit postings may only target `LIABILITY` or `REVENUE` accounts (`422` on violations). Automated triage (`ledgerguard.triage.suspense-account-code`) and Four-Eyes Maker-Checker approvals create governed `ADJUSTMENT` entries matching break currency (`422` cross-currency & duplicate-settlement guards), and **all** journal reversals require an authenticated two-step flow (`POST /api/v1/journals/{id}/reversal-requests` using `authentication.getName()` followed by `POST /api/v1/reversal-requests/{requestId}/approve` by a distinct `OPS_CHECKER`, `SENIOR_CHECKER`, or `ADMIN` different from both the requester and original journal creator; direct single-call `/api/v1/journals/{id}/reverse` returns `422`). `DUPLICATE_SETTLEMENT` breaks can be explicitly transitioned to `DISMISSED` via `POST /api/v1/reconciliation/breaks/{breakId}/dismiss-duplicate` (`OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `ADMIN`) without blocking original unresolved breaks.
   - Mutation requests require `Idempotency-Key` with canonicalized SHA-256 payload hashing (`409 Conflict` on payload drift).

3. **Upload Bounds, Tightened Reconciliation Tolerance & CSV Injection Defense (`application.yml`, `SettlementCsvParser`, `ReconciliationProperties`, `V3`, `V12`):**
   - Multipart uploads are capped at `2MB` (`spring.servlet.multipart.max-file-size` / `max-request-size`), CSV batches at `5,000` rows, and JSON settlement batches at `1,000` items (`CreateSettlementBatchRequest` + `ReconciliationEngineService`).
   - CSV ingestion rejects spreadsheet formula-injection prefixes (`=`, `+`, `@`, `\t`, `\r`) across string cells with `400 Bad Request`.
   - Flyway `V12` partial unique index `uq_settlement_items_matched_journal_entry` prevents concurrent batches from double-claiming the same ledger journal entry, while Pass 1–3 enforce matching currency, exact delimited token + minor-unit amount equality in Pass 3, and a tightened fee tolerance (`200` bps / `2%` + `200` paise / `₹2.00` buffer) routing larger fee shortfalls to `OPS_CHECKER` review.

4. **AI PII Redaction & Deterministic Guardrails (`PiiRedactor`, `TriageInvestigationTools`, `TriagePolicyGuardrailService`):**
   - Emails, UPI handles/VPAs (including trailing-punctuation `ravi@okaxis.` and hyphen-delimited `UPI-ravi@okaxis-REF12` -> `[REDACTED_UPI]`), case-insensitive PANs (`[REDACTED_PAN]`), Indian phone numbers, formatted 12-digit Aadhaar numbers, and 15-digit Amex / 16-digit formatted or raw 10–19 digit card/account numbers (`[REDACTED_CARD]` / `[REDACTED_NUMBER]`) are scrubbed across `SpringAiTriageModelClient`, all 4 `@Tool` investigation methods (`TriageInvestigationTools`), persistence, and `pgvector` embeddings (verified across `25/25` `TriageRedTeamEvalIT` cases with mocked/spied `TriageModelClient` + boundary unit suites).
   - AI triage tools are read-only; deterministic Java guardrails (`0.7000` confidence floor, variance cap, active currency-matched & action-configured debit/credit account allowlist with `WRITE_OFF_VARIANCE` blocked, ₹5,000 `REQUIRES_SENIOR_APPROVAL` gate, non-blank rationale) cannot be overridden by prompts or RAG precedents.

5. **Four-Eyes Governance & Keyed HMAC-SHA256 Audit Chain (`ApprovalService`, `AuditChainService`, `V5`, `V11`, `V12`):**
   - Makers and Checkers must have distinct JWT `sub` principals (case/whitespace normalized; self-approval rejected with `422 Unprocessable Entity`), with anti-spoofing identity binding in `ApprovalController`. Approving `REQUIRES_SENIOR_APPROVAL` proposals requires `SENIOR_CHECKER` or `ADMIN` (`403` for standard `OPS_CHECKER`).
   - State mutations (including `RECONCILIATION_BATCH_UPLOADED`) append to `audit_chain_events` keyed with **HMAC-SHA256** (`ledgerguard.security.audit-hmac-secret`) over all 9 canonical fields, verified in constant-memory 500-row pages (`PageRequest` + `EntityManager.clear()` per page + short-TTL cached summary invalidated on `recordEvent`), and protected by PostgreSQL triggers (`BEFORE UPDATE OR DELETE OR TRUNCATE`, with zero session bypass GUCs).
   - `ReconciliationBatchCompleted` outbox/Kafka payloads publish batch IDs, status, and aggregate counts only (`BatchCompletedOutboxEvent`), omitting raw settlement item arrays and unredacted narrations.

6. **CI Supply-Chain Hygiene, Compose Env Wiring & Known Limitations:**
   - A reference payments ledger for learning and demonstration. Not independently audited. Do not use it with real money without your own security review.
   - `.github/workflows/ci.yml` executes automated secret scanning (`git grep -nE`) on tracked source/config files, `node --check`, Maven test suites, and a SHA-pinned Trivy filesystem CVE scan (`aquasecurity/trivy-action@57a97c7e7821a5776cebc9bb87c984fa69cba8f1`, `HIGH,CRITICAL`), while `docker-compose.yml` explicitly wires `LEDGERGUARD_DEV_AUTH_ENABLED=${LEDGERGUARD_DEV_AUTH_ENABLED:-false}`.
   - Automated verification in CI run `49121433844` covers **142 non-Docker unit/WebMvc/Modulith tests across 41 `*Test`/`*Tests` classes** plus **11 Testcontainers `*IT` suites (19 integration tests; 161 total tests across 52 classes)** exercising Flyway `V1`–`V16`. Declared/verified runtime components include **Spring Boot `4.2.0`** (`Spring Framework 7.1.0`, `Tomcat 11.0.27`, `Micrometer 1.18.0`, `PostgreSQL JDBC 42.7.14`), **Spring Modulith `2.2.0`**, **Spring AI `2.1.0`**, **SpringDoc OpenAPI `3.2.1`**, `snappy-java 1.1.10.12`, `at.yawk.lz4:lz4-java 1.11.4`, and **Testcontainers `2.0.5`**.
   - See [Known Limitations](README.md#known-limitations-single-node-reference-scope) for boundaries:
     - (a) Any database role with the app's `INSERT`/`UPDATE` rights can add extra balanced postings to an existing journal or change `accounts.balance_paise` directly; (b) a table owner or superuser can also disable the triggers (a non-owner runtime role helps with (b), not (a)).
     - LLM triage (`TriageService.triageBreak`) runs inside `@Transactional`; approval comments have no length limit; not load tested; single-tenant bearer JWT; per-node rate limits & global `Idempotency-Key` namespace; WORM shipping needed for audit tail-truncation visibility; and governed non-`PAYMENT` ingestion routing.
