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

1. **Fail-Closed Authentication & Opt-In CORS (`SecurityConfig`, `JwtTokenService`):**
   - Stateless HMAC-SHA256 JWT validation using constant-time signature comparison, issuer validation, and expiration checks (`401`/`403` rendered via RFC 9457 `ProblemDetail` + `correlationId`).
   - Startup fails closed (`IllegalStateException`) in `prod` and `cloud` profiles if `ledgerguard.security.jwt-secret` is blank, shorter than 32 bytes, or matches a known dev/placeholder secret.
   - `POST /api/v1/dev/**` endpoints are disabled in `prod` (`@Profile("!prod")`).
   - `CORS_ALLOWED_ORIGINS` defaults to empty/opt-in in `application-cloud.yml` (`*` wildcard disabled by default).
   - Security headers explicitly enforce `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, and `Referrer-Policy: no-referrer`.

2. **Double-Entry Zero-Sum & Concurrency Invariants (`V1`, `V2`, `V6`, `V8`):**
   - Monetary amounts are stored exclusively as integer `BIGINT` paise (`amount_paise > 0`), verified at commit by deferred PostgreSQL constraint trigger `trg_enforce_journal_entry_balance` (`SUM(DEBIT) == SUM(CREDIT)`).
   - Account row locks are acquired in canonical ascending UUID order (`ORDER BY id ASC`) to prevent AB-BA deadlocks.
   - Posted journals are immutable; corrections use linked contra-entry `REVERSAL` journals.
   - Mutation requests require `Idempotency-Key` with canonicalized SHA-256 payload hashing (`409 Conflict` on payload drift).

3. **Upload Bounds & CSV Formula-Injection Defense (`application.yml`, `SettlementCsvParser`):**
   - Multipart uploads are capped at `2MB` (`spring.servlet.multipart.max-file-size` / `max-request-size`).
   - Settlement CSV ingestion enforces a `5,000`-row cap and rejects spreadsheet formula-injection prefixes (`=`, `+`, `@`, `\t`, `\r`) across string cells with `400 Bad Request`.

4. **AI PII Redaction & Deterministic Guardrails (`PiiRedactor`, `TriagePolicyGuardrailService`):**
   - Emails, PANs, Indian phone numbers, and 10–16 digit/formatted card/account numbers are redacted before external LLM calls, persistence, or `pgvector` embeddings.
   - AI triage tools are read-only; 5 deterministic Java guardrails (`0.7000` confidence floor, variance cap, active chart allowlist, ₹5,000 senior approval gate, non-blank rationale) cannot be overridden by prompts or RAG precedents.

5. **Four-Eyes Segregation of Duties & Tamper-Evident Audit Chain (`ApprovalService`, `V5`):**
   - Makers and Checkers must have distinct JWT `sub` principals (case/whitespace normalized; self-approval rejected with `422 Unprocessable Entity`), with anti-spoofing identity binding in `ApprovalController`.
   - Every mutation appends to `audit_chain_events` protected by PostgreSQL trigger `trg_prevent_audit_chain_mutation` (`BEFORE UPDATE OR DELETE`) and verifiable via `GET /api/v1/audit/verify-integrity`.
