# LedgerGuard System Architecture

LedgerGuard is structured as a **Spring Modulith** modular monolith (`com.ledgerguard`) where JPA entities and Spring Data repositories are package-private, cross-module communication happens strictly via public facades/SPIs (`LedgerFacade`, `OutboxPublisher`, `AuditRecorder`, `ReconciliationFacade`, `TriageFacade`, `BreakMemoryRecorder`, `ApprovalFacade`), and structural encapsulation + zero-cycle enforcement are continuously verified by `ApplicationModules.of(LedgerGuardApplication.class).verify()` (`ModularityTests`).

---

## 1. Modular Monolith Topology (`Spring Modulith`)

Every non-open module encapsulates its domain model and persistence behind package-private classes, while `shared` (`ApplicationModule.Type.OPEN`) supplies cross-cutting security, RFC 9457 `ProblemDetail` translation (`GlobalExceptionHandler`), `CorrelationIdFilter`, `AuditHelper`, OpenAPI configuration, and `LedgerGuardMetrics`.

```mermaid
graph TD
    subgraph HTTP_UI["Client, Swagger UI & Prometheus"]
        UI["Ops & Audit Command Center UI"]
        SW["OpenAPI 3 / Swagger UI"]
        PR["Prometheus / Actuator Metrics"]
    end

    subgraph MODULES["Spring Modulith Domain Modules (com.ledgerguard)"]
        SH["shared (OPEN Kernel): JWT RBAC, ProblemDetail, LedgerGuardMetrics"]
        IN["ingestion: Payment/Journal Intake & Idempotency"]
        LE["ledger: Double-Entry Core & UUID Row Locks"]
        RE["reconciliation: 3-Pass CSV/JSON Settlement Matcher"]
        TR["triage: Spring AI, PII Redaction, Guardrails & RAG"]
        AP["approval: Four-Eyes Maker-Checker Governance"]
        OB["outbox: SKIP LOCKED Relay & Admin DLQ"]
        AU["audit: Keyed HMAC-SHA256 Append-Only Hash Chain"]
    end

    subgraph INFRA["Infrastructure & External Services"]
        PG["PostgreSQL 16 + pgvector (HNSW & Constraint Triggers)"]
        KA["Apache Kafka 3.8 KRaft (ledgerguard.domain.events)"]
        AI["Spring AI ChatClient / Gemini / Offline Fallback"]
    end

    UI --> SH
    SW --> SH
    PR --> SH

    IN --> LE
    RE --> LE
    RE --> OB
    TR --> RE
    TR --> LE
    TR --> AU
    AP --> TR
    AP --> RE
    AP --> LE
    AP --> OB
    AP --> AU
    LE --> OB
    LE --> AU
    OB --> AU

    IN -.-> SH
    LE -.-> SH
    RE -.-> SH
    TR -.-> SH
    AP -.-> SH
    OB -.-> SH
    AU -.-> SH

    LE --> PG
    IN --> PG
    RE --> PG
    TR --> PG
    AP --> PG
    OB --> PG
    AU --> PG
    OB --> KA
    TR --> AI
```

### Module & Database Ownership Matrix

| Module | Visibility | Key Java Controllers & Services | Flyway Migrations | Owned Tables & Database Invariants |
| :--- | :--- | :--- | :--- | :--- |
| `shared` | `OPEN` | `SecurityConfig`, `JwtTokenService`, `JwtAuthenticationFilter`, `ApiRateLimitFilter`, `CorrelationIdFilter`, `DevAuthController` (`local`/`dev`/`test` + `dev-auth-enabled=true`), `OpenApiConfig`, `LedgerGuardMetrics`, `GlobalExceptionHandler`, `AuditHelper` | — | — (Cross-cutting CSP-hardened security filter chain, JWT HS256 verifier, Micrometer registry, RFC 9457 mapping) |
| `ledger` | Encapsulated | `AccountController`, `JournalController`, `LedgerService` (`LedgerFacade`), `LedgerTrialBalanceProvider` | `V1`, `V2`, `V6`, `V8`, `V10`, `V11`, `V13`, `V14`, `V15` | `accounts` (`balance_paise`, `allow_overdraft`), `journal_entries` (`currency`, `reversed_journal_id`, `reversal_reason`), `journal_postings` (`trg_enforce_journal_entry_balance`, `V11` currency triggers, `V13` immutability triggers), `journal_reversal_requests` (`V15`) |
| `ingestion` | Encapsulated | `IngestionController`, `IdempotentIngestionService`, `DevDemoController` & `DemoDataSeederService` (`local`/`dev`/`test`) | `V1`, `V14`, `V15` | `idempotency_keys` (SHA-256 `request_hash`, cached `response_status`/`response_body`) |
| `outbox` | Encapsulated | `TransactionalOutboxService` (`OutboxPublisher`), `OutboxRelayScheduler`, `OutboxRelayWorker`, `KafkaOutboxTransport`, `InMemoryOutboxTransport`, `DomainEventInboxConsumer`, `OutboxController`, `OutboxDeadLetterService` | `V1`, `V7`, `V10` | `outbox_events` (`idx_outbox_events_pending_relay`, `last_error`), `processed_inbox_events` |
| `reconciliation` | Encapsulated | `ReconciliationController`, `ReconciliationEngineService` (`ReconciliationFacade`), `SettlementCsvParser` | `V3`, `V10`, `V12` | `settlement_batches` (`file_sha256`), `settlement_items`, `reconciliation_breaks` (`V12` partial unique claim index) |
| `triage` | Encapsulated | `TriageController`, `TriageService` (`TriageFacade`), `TriageInvestigationTools`, `PiiRedactor`, `TriagePolicyGuardrailService`, `BreakEmbeddingService`, `BreakMemoryService` | `V4`, `V9` | `break_triage_proposals`, `resolved_break_memories` (`vector(64)`, `idx_resolved_break_memories_embedding` HNSW) |
| `approval` | Encapsulated | `ApprovalController`, `ApprovalService` (`ApprovalFacade`) | `V4`, `V10`, `V16` | `adjustment_approvals` (Maker/Checker separation, `posted_journal_entry_id`, `SUPERSEDED` status in `V16`) |
| `audit` | Encapsulated | `AuditController`, `AuditChainService` (`AuditRecorder`, `AuditFacade`) | `V5`, `V11` | `audit_chain_events` (`sequence_number`, `previous_hash`, `record_hash`, keyed HMAC-SHA256, `V11` non-bypassable mutation/truncate triggers) |

---

## 2. Flow A — Idempotent Payment Capture & Transactional Outbox Relay

This flow demonstrates how LedgerGuard guarantees deadlock-free concurrency, SHA-256 idempotent deduplication, database-enforced double-entry zero-sum accounting, tamper-evident audit chaining, and poison-pill-resilient Kafka delivery within a single ACID boundary.

```mermaid
sequenceDiagram
    autonumber
    actor Client as Client / Ops Console
    participant Sec as SecurityConfig & JwtFilter
    participant Ing as IngestionController
    participant Idem as IdempotentIngestionService
    participant Led as LedgerService
    participant PG as PostgreSQL 16 (ACID & Triggers)
    participant Out as TransactionalOutbox & AuditChain
    participant Relay as OutboxRelayWorker
    participant Kafka as Apache Kafka (KRaft)

    Client->>Sec: POST /api/v1/payments (Bearer JWT, Idempotency-Key)
    Sec-->>Client: 401/403 RFC 9457 ProblemDetail (if invalid/unauthorized)
    Sec->>Ing: Forward authenticated request (INGESTION or ADMIN)
    Ing->>Idem: executeIdempotent(key, CapturePaymentRequest, action)
    Idem->>PG: INSERT INTO idempotency_keys ON CONFLICT DO NOTHING + SELECT FOR UPDATE

    alt Request SHA-256 hash differs from stored request_hash
        Idem-->>Client: 409 Conflict (Payload mutation rejected)
    else Previously completed with response_status != null
        Idem-->>Client: 201 Created (Replay stored response_body)
        Ing->>Ing: metrics.recordPaymentCaptured(replayed=true)
    else New Idempotency-Key execution
        Idem->>Led: postJournalEntry(PostJournalCommand)
        Led->>PG: Sort UUIDs ascending + SELECT ... FOR UPDATE (accounts)
        Led->>Led: Apply debit/credit deltas & check ASSET overdraft guard
        Led->>PG: INSERT journal_entries & journal_postings
        Led->>Out: enqueue(JournalEntryPosted) & recordEvent(JOURNAL_ENTRY_POSTED)
        Out->>PG: pg_advisory_xact_lock + INSERT outbox_events (PENDING) & audit_chain_events
        PG->>PG: COMMIT -> Fire trg_enforce_journal_entry_balance (DEBIT == CREDIT)
        Idem->>PG: Persist response_status=201 & JSONB response_body
        Ing->>Ing: metrics.recordPaymentCaptured(replayed=false)
        Ing-->>Client: 201 Created (PostedJournalResult)
    end

    loop Every 500ms (OutboxRelayScheduler -> OutboxRelayWorker)
        Relay->>PG: SELECT ... FOR UPDATE SKIP LOCKED (status = PENDING)
        Relay->>Kafka: Publish OutboxEventEnvelope (key = aggregateId)
        alt Publish succeeds
            Relay->>PG: UPDATE outbox_events SET status = PUBLISHED
        else Retry count reaches MAX_ATTEMPTS (5)
            Relay->>PG: UPDATE outbox_events SET status = DEAD_LETTER, last_error = ...
        end
    end
```

---

## 3. Flow B — 3-Pass Reconciliation, Guardrailed AI Triage & Four-Eyes Maker-Checker

This flow traces settlement CSV ingestion through deterministic 3-pass matching, PII-redacted `pgvector` RAG triage gated by deterministic Java guardrails, Four-Eyes Maker-Checker approval with JWT `sub` anti-spoofing, and closed-loop historical memory capture.

```mermaid
sequenceDiagram
    autonumber
    actor Maker as Ops Maker (ops.alice)
    actor Checker as Ops Checker (lead.bob)
    participant Rec as ReconciliationController & Engine
    participant Tri as TriageController & Service
    participant Rag as pgvector & TriageModelClient
    participant Pol as TriagePolicyGuardrailService
    participant App as ApprovalController & Service
    participant Led as LedgerService
    participant Aud as AuditChainService & PostgreSQL

    Maker->>Rec: POST /api/v1/reconciliation/batches/upload (CSV)
    Rec->>Aud: Verify file_sha256 uniqueness & load candidate journals (+/-72h)
    Rec->>Rec: Run Pass 1 Exact -> Pass 2 MDR+GST Tolerance -> Pass 3 Fuzzy Window
    Rec->>Aud: Persist settlement_items & OPEN reconciliation_breaks (V3)
    Rec-->>Maker: 201 Created (ReconciliationBatchSummary)

    Maker->>Tri: POST /api/v1/triage/breaks/{breakId}
    Tri->>Rag: PiiRedactor masks narration -> query resolved_break_memories (HNSW cosine >= 0.55)
    Tri->>Rag: Invoke TriageModelClient (read-only tools) -> TriageProposalOutput
    Tri->>Pol: Evaluate confidence >= 0.70, configured accounts & currency, variance cap, ₹5k threshold
    Pol-->>Tri: PASSED | REQUIRES_SENIOR_APPROVAL | BLOCKED_BY_GUARDRAIL
    Tri->>Aud: Transition break OPEN -> AI_TRIAGED & record BREAK_TRIAGED audit event
    Tri-->>Maker: 201 Created (BreakTriageProposalView)

    Maker->>App: POST /api/v1/approvals (proposalId, makerComment)
    App->>App: Assert JWT sub == makerUserId & block if BLOCKED_BY_GUARDRAIL / ESCALATE
    App->>Aud: Save adjustment_approvals (PENDING_CHECKER) & transition break -> PENDING_APPROVAL
    App-->>Maker: 201 Created (AdjustmentApprovalView)

    Checker->>App: POST /api/v1/approvals/{approvalId}/decision (APPROVE / REJECT)
    App->>App: Assert OPS_CHECKER/ADMIN role & checkerUserId != makerUserId (422 if self-approval)

    alt Decision == APPROVE
        App->>Led: postJournalEntry(EntryType.ADJUSTMENT)
        Led->>Aud: Commit adjustment + trg_enforce_journal_entry_balance
        App->>Aud: Transition break -> RESOLVED & record BreakAdjustmentApproved outbox
        App->>Rag: BreakMemoryRecorder embeds PII-redacted precedent -> resolved_break_memories (V9)
        App-->>Checker: 200 OK (APPROVED_AND_POSTED)
    else Decision == REJECT
        App->>Aud: Mark REJECTED & return break to AI_TRIAGED (excluded from pgvector RAG)
        App-->>Checker: 200 OK (REJECTED)
    end
```

---

## 4. Cross-References

- **[Architecture Decision Records (`docs/adr/README.md`)](adr/README.md):** Detailed rationale and trade-offs for ADR-0001 through ADR-0005.
- **[AI Guardrail & Red-Team Scorecard (`docs/AI_EVAL_SCORECARD.md`)](AI_EVAL_SCORECARD.md):** Live 25-case benchmark report verifying 100% guardrail containment and 100% PII redaction.
- **[Free-Tier Cloud Deployment Guide (`docs/FREE_TIER_DEPLOYMENT.md`)](FREE_TIER_DEPLOYMENT.md):** `$0/month` Render + Neon PostgreSQL (`pgvector`) + Upstash Serverless Kafka architecture and `prod` JWT security setup.
