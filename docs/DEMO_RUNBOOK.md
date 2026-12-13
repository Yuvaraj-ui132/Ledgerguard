# LedgerGuard 5-Minute Interactive Demo Runbook

Walk through LedgerGuard's complete financial ledger, 3-pass reconciliation, guardrailed AI triage, Four-Eyes Maker-Checker governance, and cryptographic audit chain in **5 minutes** using the embedded **Ops & Audit Command Center** (`http://localhost:8080/`).

---

## Prerequisites

### 1. Local Full-Stack Launch (Recommended for Interactive Demo)

Start PostgreSQL 16 (`pgvector`), Apache Kafka (KRaft), and LedgerGuard together:

```bash
docker compose up --build
```

Or run the Spring Boot application directly against local/Docker PostgreSQL and Kafka:

```bash
mvn spring-boot:run
```

Once `/actuator/health` reports `UP`, open:
- **Ops Command Center UI:** `http://localhost:8080/`
- **Interactive Swagger UI (OpenAPI 3):** `http://localhost:8080/swagger-ui.html` (also linked as **API Docs (Swagger)** in the top header bar)

### 2. Cloud `prod` / `cloud` Mode Note

In `prod` or `cloud` deployments (see [Free-Tier Cloud Deployment Guide](FREE_TIER_DEPLOYMENT.md)), dev endpoints are registered **only** under `@Profile({"local", "dev", "test"})` (and `POST /api/v1/dev/token` additionally requires `ledgerguard.security.dev-auth-enabled=true`), so `POST /api/v1/dev/token` and `POST /api/v1/dev/seed-demo` are disabled in `cloud`/`prod` for security.
- Instead of the 1-click persona buttons, click **Custom JWT** in the top header bar, paste a valid Bearer JWT into `#manual-jwt-input`, and click **Apply Token**.
- OpenAPI / Swagger UI (`springdoc.api-docs.enabled`, `springdoc.swagger-ui.enabled`) is also disabled by default outside `local`, `dev`, and `test` profiles.
- When running locally with `docker compose up --build`, set `LEDGERGUARD_DEV_AUTH_ENABLED=true` in `.env` if you want the 1-click persona buttons (`POST /api/v1/dev/token`) enabled; it defaults to `false`.

---

## Persona & RBAC Quick Reference (Top Header Bar)

The header bar lets you switch authenticated JWT identities (`POST /api/v1/dev/token`) in 1 click to demonstrate strict Spring Security RBAC across tabs:

| Persona Button | Username | Role | Key Permissions Demonstrated |
| :--- | :--- | :--- | :--- |
| **Ops Maker** *(auto-selected on load)* | `ops.alice` | `OPS_MAKER` | Seed demo sandbox (`local`/`dev`), request reversals (`POST /api/v1/journals/{id}/reversal-requests`), upload CSVs, dismiss duplicate breaks, run AI triage, submit Maker proposals |
| **Ingestion** | `svc.ingestion` | `INGESTION` | Capture `PAYMENT` journals (`POST /api/v1/payments`, `POST /api/v1/journals`) |
| **Ops Checker** | `lead.bob` | `OPS_CHECKER` | Approve/reject queued Maker adjustments & two-step journal reversals (distinct from requester & original creator), dismiss duplicate breaks |
| **Auditor** | `audit.carol` | `AUDITOR` | Inspect live Micrometer metrics (`/actuator/metrics/*`), verify keyed HMAC-SHA256 audit hash chain |
| **Admin** | `admin.dave` | `ADMIN` | Cross-module admin access including Outbox Dead-Letter Queue (`DLQ`) inspection & event replay |

---

## Timed 5-Minute Walkthrough

### Step 1 (`0:00 – 1:00`) — Bootstrap & Double-Entry Trial Balance (`Tab 1`)

**Goal:** Seed canonical accounts and payments idempotently, then verify `Debits == Credits` in integer paise.

1. Confirm the active tab is **`1. Double-Entry Ledger & Ingestion`** (`tab-ledger`) and the header badge shows **`Ops Maker`** (`ops.alice`) and **`API: UP`**.
2. In the **Quickstart Sandbox Bar** (`#seed-bar`), click **`Seed Demo Ledger & Sample CSV`**.
   - `POST /api/v1/dev/seed-demo` seeds **5** canonical accounts (`DEMO_SETTLEMENT_CLEARING`, `DEMO_GATEWAY_FEE_EXPENSE`, `DEMO_GST_INPUT_CREDIT`, `DEMO_MERCHANT_PAYABLE`, `SUSPENSE-CLEARING`), 3 payment journals (`RZP_TXN_901` = `10,000` paise, `RZP_TXN_902` = `25,000` paise, `RZP_TXN_903` = `50,000` paise), and caches the sample Razorpay CSV in `#seed-status-badge` (`5 Demo Accounts • 3 Payments • Sample CSV Ready`).
   - *(Optional verification)* Click **`Seed Demo Ledger & Sample CSV`** a second time to observe `alreadySeeded = true` and a `"Demo Data Reused (Idempotent)"` toast with zero duplicate postings.
3. Inspect **Chart of Accounts & Live Trial Balance**:
   - `DEMO_SETTLEMENT_CLEARING` (`ASSET`): `85,000` paise (`₹850.00`)
   - `DEMO_MERCHANT_PAYABLE` (`LIABILITY`): `85,000` paise (`₹850.00`)
   - `DEMO_GATEWAY_FEE_EXPENSE` (`EXPENSE`), `DEMO_GST_INPUT_CREDIT` (`ASSET`), & `SUSPENSE-CLEARING` (`LIABILITY`): `0` paise (`₹0.00`)
   - Verify the Trial Balance pill displays **`Debits ₹850.00 = Credits ₹850.00 • BALANCED`**.

---

### Step 2 (`1:00 – 2:00`) — Idempotent Capture, `409` Conflict & Contra-Entry Reversal (`Tab 1`)

**Goal:** Prove idempotency replay safety, SHA-256 payload-drift rejection (`409 Conflict`), and immutable contra-entry reversals.

1. In the top **Persona Switcher**, click **`Ingestion`** (`svc.ingestion`) — payment capture (`POST /api/v1/payments` / `POST /api/v1/journals` with `EntryType.PAYMENT` only) is restricted to `INGESTION` or `ADMIN`.
2. Under **Idempotent Payment Capture & Replay Sandbox**:
   - Keep or regenerate `Idempotency-Key` (click **`New Key`**), keep **Gateway Payment Ref** (e.g., `RZP_TXN_LIVE_01`) and **Amount (Paise)** (`12500` / `₹125.00`), and verify **Debit Account** (`DEMO_SETTLEMENT_CLEARING`, `ASSET`) and **Credit Account** (`DEMO_MERCHANT_PAYABLE`, `LIABILITY`).
   - Click **`Capture Payment`**. Observe `201 Created`, **`NEW POSTING`** in the result box, and the Trial Balance incrementing cleanly to `₹975.00 = ₹975.00 • BALANCED`.
3. **Replay Test (Zero Duplicate Posting):**
   - Without changing any fields or `Idempotency-Key`, click **`Replay Same Idempotency Key`**.
   - Observe the identical `journalEntryId` returned (`IDEMPOTENT REPLAY`) and verify Trial Balance totals stay unchanged at `₹975.00`.
4. **Payload-Drift Guard (`409 Conflict`):**
   - Keep the **same `Idempotency-Key`**, change **Amount (Paise)** from `12500` to `12600`, and click **`Replay Same Idempotency Key`** again.
   - Observe the **`409 Conflict`** toast/banner rejecting canonical SHA-256 payload drift on a used idempotency key.
5. **Authenticated Two-Step Contra-Entry Reversal:**
   - Switch to **`Ops Maker`** (`ops.alice`), locate `RZP_TXN_LIVE_01` in **Recent Double-Entry Journals & Immutable Contra-Entry Reversal**, click **`Request Reversal`**, enter a reason, and click **`Submit Reversal Request`** (`POST /api/v1/journals/{id}/reversal-requests`).
   - Observe the new `PENDING` entry in **Pending & Recent Reversal Requests** (`requestedBy = ops.alice`).
   - Switch to **`Ops Checker`** (`lead.bob`) — or **`Admin`** (`admin.dave`) — and click **`Approve Reversal`** (`POST /api/v1/reversal-requests/{requestId}/approve`) *(or click **`Reject`** via `POST /api/v1/reversal-requests/{requestId}/reject` to cancel a pending request without mutating the ledger)*. Observe the original journal marked `REVERSED`, a new `REVERSAL` contra-entry row appended (never `DELETE`/`UPDATE`), and the Trial Balance returning to `₹850.00 = ₹850.00 • BALANCED`.

---

### Step 3 (`2:00 – 3:15`) — 3-Pass Settlement Reconciliation & Guardrailed `pgvector` AI Triage (`Tab 2`)

**Goal:** Run the deterministic 3-pass matcher on a gateway CSV, inspect fee/missing breaks, and execute `pgvector`-grounded AI triage with hard guardrail enforcement.

1. Switch persona back to **`Ops Maker`** (`ops.alice`) in the top header bar *(required so `ops.alice` owns the CSV upload and Maker submission for Step 4's Four-Eyes demonstration)*.
2. Click tab **`2. 3-Pass Reconciliation & AI Triage`** (`tab-recon`).
3. Under **3-Pass Gateway Settlement CSV Upload & Batch History**:
   - Click **`Load Sample Razorpay CSV`** to populate the CSV preview with the 3 seeded rows:
     - `RZP_TXN_901` (`10000` paise, Pass 1 exact match)
     - `RZP_TXN_902` (`24410` paise settled, `590` paise MDR + 18% GST fee vs `25000` paise ledger entry — Pass 2 fee-adjusted match within `200 bps + 200p` tolerance)
     - `RZP_TXN_999` (`15000` paise settled, missing in internal ledger)
   - Click **`Run 3-Pass Reconciliation`** (`POST /api/v1/reconciliation/batches/upload`).
4. Inspect the **Reconciliation Breaks Workbench** below:
   - Observe the **`MISSING_INTERNAL_ENTRY`** break generated for `RZP_TXN_999` with exact integer paise variance (`+15000` paise). *(Any `DUPLICATE_SETTLEMENT` copy created by re-uploading an unsettled reference can also be cleared via **`Dismiss Duplicate`** without blocking the original break.)*
5. Click **`AI Triage`** on `RZP_TXN_999`:
   - In **Guardrailed AI Triage & pgvector RAG Precedents**, inspect:
     - **Proposed Action** (`POST_UNMATCHED_SETTLEMENT_CREDIT` routing from `DEMO_SETTLEMENT_CLEARING` to `SUSPENSE-CLEARING`), **Confidence Score**, and **Deterministic Guardrail Verdict** (`PASSED`, `REQUIRES_SENIOR_APPROVAL`, or `BLOCKED_BY_GUARDRAIL` if policy limits are breached).
     - **Retrieved `pgvector` RAG Precedents** showing HNSW cosine similarity matches from historical resolved breaks (see [AI Eval Scorecard](AI_EVAL_SCORECARD.md) for benchmark precision).
   - *(Optional)* Click **`Re-run AI Analysis`** to compare output or inspect guardrail violations.
6. On a break with a non-blocked recommendation, enter a **Maker Rationale** in `#triage-maker-notes` and click **`Submit Proposal to Checker Queue`**.

---

### Step 4 (`3:15 – 4:15`) — Four-Eyes Segregation of Duties (`Tab 3`)

**Goal:** Verify that the Maker (`ops.alice`) cannot self-approve their own adjustment, then switch to an independent Checker (`lead.bob`) to atomically post the adjustment journal.

1. Stay logged in as **`Ops Maker`** (`ops.alice`) and click tab **`3. Four-Eyes Maker-Checker Queue`** (`tab-approvals`).
2. Locate your newly queued `PENDING_CHECKER` row:
   - Note the amber **`SELF-APPROVAL BLOCKED`** badge next to `makerUserId = ops.alice`.
   - *(Optional)* Click **`Approve & Post`** as `ops.alice` to confirm that Spring Security / Maker-Checker enforcement rejects self-approval (`403 Forbidden` / `422` Segregation-of-Duties violation).
3. In the top **Persona Switcher**, click **`Ops Checker`** (`lead.bob`).
4. Notice the `SELF-APPROVAL BLOCKED` restriction clears for `lead.bob`. Enter/confirm the Checker decision note and click **`Approve & Post`** (`POST /api/v1/approvals/{approvalId}/decision`).
   - Status transitions to **`APPROVED_AND_POSTED`** with a linked `postedJournalEntryId`.
   - *(Optional)* Switch back to Tab 1 and refresh **Chart of Accounts & Live Trial Balance** to verify the adjustment posting kept `Debits == Credits` (`BALANCED`).

---

### Step 5 (`4:15 – 5:00`) — `4. SHA-256 Audit Chain & Outbox DLQ`, Micrometer Telemetry & Swagger UI (`Tab 4`)

**Goal:** Verify cryptographic tamper-evidence across every ledger and approval mutation, inspect live SRE telemetry, and review OpenAPI contracts (`local`/`dev`).

1. In the top **Persona Switcher**, click **`Auditor`** (`audit.carol`) *(or **`Admin`** `admin.dave` if you also want to inspect/replay the Outbox DLQ)*.
2. Click tab **`4. SHA-256 Audit Chain & Outbox DLQ`** (`tab-audit`).
3. Under **Live Micrometer Domain Telemetry** (`#telemetry-metrics-panel`), click **`Refresh Metrics`** to view live Actuator counts populated during Steps 1–4:
   - `Journals Posted` (`ledgerguard.ledger.journals.posted`)
   - `Payments Processed` (`ledgerguard.ingestion.payments`)
   - `Breaks Detected` (`ledgerguard.reconciliation.breaks`)
   - `AI Triage Runs` (`ledgerguard.triage.decisions`)
   - `Checker Decisions` (`ledgerguard.approvals.decisions`)
   - `DLQ Replays` (`ledgerguard.outbox.dlq.replays`)
4. Under **SHA-256 Tamper-Evident Audit Chain & Integrity Verifier** (`#audit-chain-panel`):
   - Inspect sequential `Seq #`, `Actor`, `Prev Hash`, and `Entry Hash` columns.
   - Click **`Verify SHA-256 Chain`** (`GET /api/v1/audit/verify-integrity`, verifying the keyed **HMAC-SHA256** chain in the backend) and confirm the emerald badge updates to **`CHAIN INTACT (N entries verified)`**.
5. Under **Transactional Outbox Dead-Letter Queue (DLQ) & Admin Replay** (`#outbox-dlq-panel`):
   - Switch to **`Admin`** (`admin.dave`) if viewing as `audit.carol`; confirm **`0 Dead-Lettered`** (or replay any dead-lettered event via **`Replay Event`**).
6. Click **`API Docs (Swagger)`** (`/swagger-ui.html`) in the top header bar to inspect the OpenAPI 3 specification and `bearerAuth` JWT security scheme (`GET /v3/api-docs`).

---

## Further Reading

- **End-to-End Architecture & Lifecycle Diagrams:** [System Architecture Guide](ARCHITECTURE.md)
- **Design Tradeoffs & Database Invariants:** [Architecture Decision Records (ADR-0001 – ADR-0005)](adr/README.md)
- **AI Guardrail & RAG Benchmark:** [AI Eval Scorecard](AI_EVAL_SCORECARD.md)
- **Cloud Production Deployment ($0/month):** [Free-Tier Cloud Deployment Guide](FREE_TIER_DEPLOYMENT.md)
