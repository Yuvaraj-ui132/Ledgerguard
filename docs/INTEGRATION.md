# LedgerGuard Integration Guide

This document summarizes how an external payments service (such as **Rayspay**) integrates with **LedgerGuard** as a pinned, released container service over HTTP and PostgreSQL/Kafka.

---

## a) Money Amounts & Currencies

- **Unit:** All monetary values are stored and transmitted as **integers in minor units (paise)** — never decimals or floating-point numbers.
- **Database column types (`V1`, `V11`):**
  - `accounts.balance_paise`: `BIGINT NOT NULL DEFAULT 0`
  - `journal_postings.amount_paise`: `BIGINT NOT NULL CHECK (amount_paise > 0)`
  - `accounts.currency`, `journal_entries.currency`, `journal_postings.currency`: `CHAR(3) NOT NULL DEFAULT 'INR' CHECK (char_length(trim(currency)) = 3)`
- **Java types:**
  - Entities & read views (`AccountEntity`, `AccountView`, `JournalPostingEntity`, `PostingSummary`, `JournalEntryView`): primitive `long` (`balancePaise`, `amountPaise`, `totalAmountPaise`).
  - Ingestion request DTOs (`CreateJournalRequest.PostingRequest`, `CapturePaymentRequest`): `Long` (`@NotNull @Positive`).
- **Allowed currencies & consistency rules:**
  - When `currency` is `null` or blank, `LedgerService` defaults it to `"INR"`.
  - Otherwise, any 3-letter code (trimmed and uppercased, e.g. `"INR"`, `"USD"`) is accepted (`normalized.length() == 3`); there is no hardcoded currency allowlist.
  - **Single-currency invariant (`V11` triggers + service validation):** Every posting and participating account in a journal entry must have the exact same 3-letter currency.

---

## b) REST Endpoints for an External Payments Service

All endpoints below require `Authorization: Bearer <HS256-JWT>` and are subject to `ApiRateLimitFilter` (`ledgerguard.security.api-rate-limit-per-minute`, default `300` req/min).

### 1. Create an Account

- **Method & Path:** `POST /api/v1/accounts`
- **Required JWT role:** `OPS_MAKER`, `OPS_CHECKER`, or `ADMIN` (`allowOverdraft=true` requires `ADMIN`; `INGESTION` alone is rejected with `403`).
- **Required headers:** `Authorization: Bearer <token>`, `Content-Type: application/json` (no `Idempotency-Key` header).
- **Request body (`CreateAccountRequest`):**
  - `code` (`String`, required, non-blank, max 64, unique)
  - `name` (`String`, required, non-blank, max 255)
  - `accountType` (`AccountType`, required: `ASSET`, `EXPENSE`, `LIABILITY`, `EQUITY`, `REVENUE`, or `CLEARING`)
  - `currency` (`String`, optional, 3-char ISO code, defaults to `"INR"`)
  - `allowOverdraft` (`Boolean`, optional, defaults to `false`; `ADMIN`-only when `true`)
- **Response (`201 Created`, `AccountView`):**
  - `id` (`UUID`), `code`, `name`, `accountType`, `currency`, `balancePaise` (`long`), `allowOverdraft` (`boolean`), `createdAt` (`Instant`)

### 2. Post a Balanced Journal Entry (Capture)

Direct `PAYMENT` ingestion is available via two endpoints (both block non-`PAYMENT` entry types and reject `referenceId` prefixes `ADJ-` / `REV-` with `422`):

#### Option A: 2-leg capture shorthand — `POST /api/v1/payments`
- **Required JWT role:** `INGESTION` or `ADMIN`.
- **Required headers:** `Authorization: Bearer <token>`, `Content-Type: application/json`, `Idempotency-Key` (non-blank, max 128).
- **Request body (`CapturePaymentRequest`):**
  - `referenceId` (`String`, required, non-blank, max 128, case-insensitively unique)
  - `sourceAccountId` (`UUID`, required — credited; must be `LIABILITY` or `REVENUE`)
  - `clearingAccountId` (`UUID`, required — debited; must be `ASSET`)
  - `amountPaise` (`Long`, required, `> 0`)
  - `description` (`String`, required, non-blank, max 2000)
- **Response (`201 Created`, `PostedJournalResult`):**
  - `journalEntryId` (`UUID`), `referenceId`, `entryType` (`"PAYMENT"`), `createdAt` (`Instant`), `postings` (list of `{ postingId, accountId, direction, amountPaise }`)

#### Option B: General balanced multi-leg payment journal — `POST /api/v1/journals`
- **Required JWT role:** `INGESTION` or `ADMIN`.
- **Required headers:** `Authorization: Bearer <token>`, `Content-Type: application/json`, `Idempotency-Key` (non-blank, max 128).
- **Request body (`CreateJournalRequest`):**
  - `referenceId` (`String`, required, non-blank, max 128)
  - `description` (`String`, required, non-blank, max 2000)
  - `entryType` (`EntryType`, required — must be `"PAYMENT"`)
  - `currency` (`String`, optional, 3-char code)
  - `postings` (`List<PostingRequest>`, 2 to 100 items, distinct `accountId` per posting):
    - `accountId` (`UUID`, required)
    - `direction` (`PostingDirection`, required: `DEBIT` must target `ASSET`; `CREDIT` must target `LIABILITY` or `REVENUE`)
    - `amountPaise` (`Long`, required, `> 0`; `SUM(DEBIT) == SUM(CREDIT)`)
    - `currency` (`String`, optional, 3-char code)
- **Response (`201 Created`, `PostedJournalResult`):**
  - `journalEntryId` (`UUID`), `referenceId`, `entryType`, `createdAt` (`Instant`), `postings` (`[{ postingId, accountId, direction, amountPaise }]`)

> **Idempotency behavior:** Both `/payments` and `/journals` hash the canonicalized JSON body with SHA-256 and lock `idempotency_keys`. Repeating the same key and payload replays the stored `201` response; reusing the key with a different payload returns `409 Conflict`.

### 3. Reverse a Journal Entry (Refund)

Direct single-call `POST /api/v1/journals/{journalId}/reverse` is **disabled** (`422`). Reversals use an authenticated **two-step Four-Eyes workflow**:

#### Step 1: Request reversal — `POST /api/v1/journals/{journalId}/reversal-requests`
- **Required JWT role:** `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, or `ADMIN`.
- **Required headers:** `Authorization: Bearer <token>`, `Content-Type: application/json`.
- **Request body (`CreateReversalRequest`):**
  - `reason` (`String`, required, non-blank, max 500)
- **Response (`201 Created`, `ReversalRequestView`):**
  - `id` (`requestId`), `journalEntryId`, `journalReferenceId`, `journalEntryType`, `currency`, `reason`, `status` (`"PENDING"`), `requestedBy`, `requestedAt`, `approvedBy`, `approvedAt`, `reversalJournalId`

#### Step 2: Approve reversal — `POST /api/v1/reversal-requests/{requestId}/approve`
- **Required JWT role:** `OPS_CHECKER`, `SENIOR_CHECKER`, or `ADMIN`. If the original journal's gross debit amount exceeds `ledgerguard.approval.senior-threshold-paise` (default `500000` paise), **`SENIOR_CHECKER` or `ADMIN`** is required (`403` otherwise).
- **Separation of duties (`422` if violated):** The approver's JWT `sub` must be distinct from both `requestedBy` and the original journal's `createdBy`.
- **Headers:** `Authorization: Bearer <token>`, optional `Idempotency-Key` (max 128; defaults to `"rev-req-" + requestId`).
- **Request body:** None.
- **Response (`201 Created`, `JournalEntryResponse`):**
  - `journalEntryId` (`UUID`), `referenceId` (`REV-...`), `description`, `entryType` (`"REVERSAL"`), `reversedJournalId`, `reversalReason`, `createdAt`, `postings` (`[{ postingId, accountId, direction, amountPaise }]`)

*(A pending request can also be rejected via `POST /api/v1/reversal-requests/{requestId}/reject` with roles `OPS_CHECKER`, `SENIOR_CHECKER`, or `ADMIN` and optional `{ "reason": "..." }`.)*

### 4. Read an Account Balance

- **Single account:** `GET /api/v1/accounts/{id}`
- **Paginated list:** `GET /api/v1/accounts?page=0&size=50`
- **Required JWT role:** `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN`, or `INGESTION`.
- **Required headers:** `Authorization: Bearer <token>`.
- **Response (`200 OK`, `AccountView` or `Page<AccountView>`):**
  - `id`, `code`, `name`, `accountType`, `currency`, `balancePaise`, `allowOverdraft`, `createdAt`

---

## c) Service JWT Issuance & Auth Configuration

- **Dev token endpoint (`POST /api/v1/dev/token`):** Active **only** when Spring profile `local`, `dev`, or `test` is active **and** `ledgerguard.security.dev-auth-enabled=true`. In `cloud`, `prod`, or default deployments it is disabled.
- **Production / service-to-service callers:** LedgerGuard has **no external IdP/JWKS** and **no production token mint endpoint**. Instead, `JwtTokenService` verifies symmetric **HS256 (`HmacSHA256`)** JWTs directly. A trusted calling service sharing the JWT signing secret must **self-sign** HS256 bearer tokens with:
  - Header: `{"alg":"HS256","typ":"JWT"}`
  - Claims:
    - `sub`: non-blank principal name (use distinct `sub` values for maker vs checker/approver roles to satisfy two-step reversal separation)
    - `roles`: array of role names (e.g. `["INGESTION"]`, `["OPS_MAKER"]`, `["OPS_CHECKER"]`)
    - `iss`: must match `ledgerguard.security.jwt-issuer`
    - `iat`, `exp`: epoch seconds (`Instant.now()` must be strictly before `exp`)
- **Configuration property names & environment variables:**
  - Signing secret: `ledgerguard.security.jwt-secret` (read from `JWT_SECRET`, `LEDGERGUARD_SECURITY_JWT_SECRET`, or `LEDGERGUARD_JWT_SECRET` depending on profile; `cloud` profile checks `${JWT_SECRET:${LEDGERGUARD_SECURITY_JWT_SECRET:${LEDGERGUARD_JWT_SECRET:}}}`). Must be at least 32 bytes and non-placeholder outside `local`/`dev`/`test`.
  - Issuer: `ledgerguard.security.jwt-issuer` (`LEDGERGUARD_JWT_ISSUER` / `LEDGERGUARD_SECURITY_JWT_ISSUER`, default `"ledgerguard"`).
  - Expiry: Verified per token via the `exp` claim in `JwtTokenService.parseAndVerify` (no server-side verifier TTL config property; `DevAuthController` defaults to `3600` seconds, clamped between `60` and `86400`).
  - Supported roles: `INGESTION`, `OPS_MAKER`, `OPS_CHECKER`, `SENIOR_CHECKER`, `AUDITOR`, `ADMIN`.
  - Audit HMAC secret (required distinct `>= 32`-byte secret at startup): `ledgerguard.security.audit-hmac-secret` (`AUDIT_HMAC_SECRET` / `LEDGERGUARD_AUDIT_HMAC_SECRET`).
  - Dev token gate: `ledgerguard.security.dev-auth-enabled` (`LEDGERGUARD_DEV_AUTH_ENABLED`, default `false`).

---

## d) Per-Merchant Accounts & Querying Postings by Reference

- **One account per merchant via API:** **Yes.** Call `POST /api/v1/accounts` (with `OPS_MAKER`, `OPS_CHECKER`, or `ADMIN` role) using a unique `code` per merchant (for example `MERCHANT_<merchantId>`), `accountType: "LIABILITY"`, and the merchant's currency. Because there is no `GET /api/v1/accounts?code=...` filter, the caller should persist the returned account `id` (`UUID`).
- **Reading all postings for a payment ID or external reference:** **Not directly supported via REST.**
  - Internally `JournalEntryRepository.findByReferenceIdIgnoreCase` and `LedgerFacade.findEntryByReferenceId` exist for reconciliation, but no REST endpoint exposes `GET /api/v1/journals/{id}` or `GET /api/v1/journals?referenceId=...`.
  - The only journal read endpoint is `GET /api/v1/journals?page=0&size=25` (`max size=100`, sorted by `createdAt DESC`), which returns `Page<JournalEntryView>` including each entry's `postings`.
  - External callers should store `journalEntryId` and `postings` directly from the `201` response of `POST /api/v1/payments`, `POST /api/v1/journals`, or `POST /api/v1/reversal-requests/{requestId}/approve` (or from outbox events).

---

## e) Outbox Events & Transports

- **Kafka topic:** Configured via `ledgerguard.outbox.topic` (`LEDGERGUARD_OUTBOX_TOPIC`), defaulting to **`ledgerguard.domain.events`**. Records are keyed by `aggregateId` (or `eventId` if null).
- **Envelope fields (`OutboxEventEnvelope`):**
  - `eventId` (`UUID` — `outbox_events.id`)
  - `aggregateType` (`String`, e.g. `"JOURNAL_ENTRY"`)
  - `aggregateId` (`UUID`, e.g. `journalEntryId`)
  - `eventType` (`String`, e.g. `"JournalEntryPosted"`, `"JournalEntryReversed"`)
  - `occurredAt` (`Instant` — `outbox_events.created_at`)
  - `payload` (`String` — JSON-serialized domain payload such as `PostedJournalResult` or `JournalEntryResponse`)
- **In-memory vs HTTP vs Kafka transport:**
  - **In-memory (`InMemoryOutboxTransport`):** Active by default when `ledgerguard.outbox.kafka-enabled=false` (`KAFKA_ENABLED=false` / `LEDGERGUARD_OUTBOX_KAFKA_ENABLED=false`). It publishes a Spring in-JVM `ApplicationEvent` (`OutboxMessage`) and marks `outbox_events.status = 'PUBLISHED'`; **no external process receives it**.
  - **HTTP transport:** **Not implemented.** LedgerGuard has no HTTP webhook outbox transport. Cross-service event delivery currently requires enabling Kafka (`LEDGERGUARD_OUTBOX_KAFKA_ENABLED=true`) and consuming `ledgerguard.domain.events`.
