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

1. **Fail-Closed Authentication, Rate Limiting & Opt-In CORS (`SecurityConfig`, `JwtTokenService`, `ApiRateLimitFilter`):**
   - Stateless HMAC-SHA256 JWT validation using constant-time signature comparison, issuer validation, and expiration checks (`401`/`403` rendered via RFC 9457 `ProblemDetail` + `correlationId`).
   - Startup fails closed (`IllegalStateException`) in `prod` and `cloud` profiles if `ledgerguard.security.jwt-secret` or `ledgerguard.security.audit-hmac-secret` is blank, shorter than 32 bytes, or matches a known dev/placeholder secret.
   - `POST /api/v1/dev/**` endpoints and demo seeders are active **only** under `@Profile({"local", "dev", "test"})` (`cloud`, `prod`, and unset profiles leave dev routes completely unregistered and unpermitted).
   - `ApiRateLimitFilter` applies per-principal / per-client-IP token-bucket throttling across `/api/v1/**` (`ledgerguard.security.api-rate-limit-per-minute`, default `300`), returning HTTP `429 Too Many Requests` (`application/problem+json` with `Retry-After`).
   - `CORS_ALLOWED_ORIGINS` defaults to empty/opt-in in `application-cloud.yml` (`*` wildcard disabled by default).
   - Security headers enforce `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, and `Referrer-Policy: no-referrer`. The Ops Console bundles self-hosted styles (`console.css`) with zero external third-party CDN `<script>` tags, and `docker-compose.yml` binds host ports strictly to `127.0.0.1`.

2. **Double-Entry Zero-Sum, Single-Currency & RBAC Invariants (`V1`, `V2`, `V6`, `V8`, `V11`):**
   - Monetary amounts are stored exclusively as integer `BIGINT` paise (`amount_paise > 0`), verified at commit by deferred PostgreSQL constraint trigger `trg_enforce_journal_entry_balance` (`SUM(DEBIT) == SUM(CREDIT)`).
   - Flyway `V11` + `LedgerService` enforce strict single-currency journals (`journal_entries.currency` & `journal_postings.currency`, verified by deferred constraint trigger `trg_enforce_journal_currency_consistency` and Java domain `422` validation).
   - Account row locks are acquired in canonical ascending UUID order (`ORDER BY id ASC`) to prevent AB-BA deadlocks.
   - Posted journals are immutable; corrections use linked contra-entry `REVERSAL` journals. `INGESTION` principals are restricted to `EntryType.PAYMENT` creation (`403` on non-`PAYMENT` journals and `/reverse`); reversals require `OPS_CHECKER`, `SENIOR_CHECKER`, or `ADMIN`.
   - Mutation requests require `Idempotency-Key` with canonicalized SHA-256 payload hashing (`409 Conflict` on payload drift).

3. **Upload Bounds, Concurrent Uniqueness & CSV Injection Defense (`application.yml`, `SettlementCsvParser`, `V3`, `V12`):**
   - Multipart uploads are capped at `2MB` (`spring.servlet.multipart.max-file-size` / `max-request-size`), CSV batches at `5,000` rows, and JSON settlement batches at `1,000` items (`CreateSettlementBatchRequest` + `ReconciliationEngineService`).
   - CSV ingestion rejects spreadsheet formula-injection prefixes (`=`, `+`, `@`, `\t`, `\r`) across string cells with `400 Bad Request`.
   - Flyway `V12` partial unique index `uq_settlement_items_matched_journal_entry` prevents concurrent batches from double-claiming the same ledger journal entry, while Pass 1–3 enforce matching currency and exact delimited token + minor-unit amount equality in Pass 3.

4. **AI PII Redaction & Deterministic Guardrails (`PiiRedactor`, `TriageInvestigationTools`, `TriagePolicyGuardrailService`):**
   - Emails, PANs, Indian phone numbers, formatted 12-digit Aadhaar numbers, and 10–16 digit/formatted card/account numbers are scrubbed across `SpringAiTriageModelClient`, all 4 `@Tool` investigation methods (`TriageInvestigationTools`), persistence, and `pgvector` embeddings.
   - AI triage tools are read-only; 5 deterministic Java guardrails (`0.7000` confidence floor, variance cap, active chart allowlist, ₹5,000 `REQUIRES_SENIOR_APPROVAL` gate, non-blank rationale) cannot be overridden by prompts or RAG precedents.

5. **Four-Eyes Governance & Keyed HMAC-SHA256 Audit Chain (`ApprovalService`, `AuditChainService`, `V5`, `V11`, `V12`):**
   - Makers and Checkers must have distinct JWT `sub` principals (case/whitespace normalized; self-approval rejected with `422 Unprocessable Entity`), with anti-spoofing identity binding in `ApprovalController`. Approving `REQUIRES_SENIOR_APPROVAL` proposals requires `SENIOR_CHECKER` or `ADMIN` (`403` for standard `OPS_CHECKER`).
   - State mutations (including `RECONCILIATION_BATCH_UPLOADED`) append to `audit_chain_events` keyed with **HMAC-SHA256** (`ledgerguard.security.audit-hmac-secret`) over all 9 canonical fields, verified in constant-memory 500-row pages (`PageRequest`), and protected by PostgreSQL triggers (`BEFORE UPDATE OR DELETE OR TRUNCATE`, with zero session bypass GUCs).
