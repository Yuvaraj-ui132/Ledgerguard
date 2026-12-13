# ADR-0005: Four-Eyes Maker-Checker Enforcement & SHA-256 Audit Chain

- **Status:** Accepted
- **Date:** 2026-12-09

## Context
Even with accurate ledger postings and AI guardrails, two insider/operator risks remain:
1. A single operator creating and approving their own adjustment proposal (or spoofing another user's ID in request bodies/headers).
2. Silent retroactive tampering (`UPDATE`/`DELETE`) of audit records to conceal fraudulent or unauthorized financial actions.

## Decision
1. **Four-Eyes Segregation of Duties & JWT Subject Anti-Spoofing:**
   - `SecurityConfig` restricts `POST /api/v1/approvals` to `OPS_MAKER`/`ADMIN` and `POST /api/v1/approvals/{approvalId}/decision` to `OPS_CHECKER`/`ADMIN`.
   - `ApprovalController` validates that any optional `makerUserId`, `checkerUserId`, or `X-User-Id` matches the authenticated JWT `sub` claim (`403 AccessDeniedException` on mismatch).
   - `ApprovalService.decide(...)` rejects `checkerUserId.equalsIgnoreCase(makerUserId)` (`422 BusinessRuleViolationException`) and blocks terminal re-decisions (`409 Conflict`).
2. **Append-Only Keyed HMAC-SHA256 Hash-Chained Audit Trail (`audit_chain_events`, `V5`, `V11`):**
   - `AuditChainService.recordEvent(...)` runs with `Propagation.MANDATORY` inside the business transaction, acquires a transaction-scoped advisory lock (`SELECT pg_advisory_xact_lock(hashtext('ledgerguard_audit_chain'))`), canonicalizes and SHA-256 hashes the payload (`payload_sha256`), and seals each row with a keyed **HMAC-SHA256** digest (`ledgerguard.security.audit-hmac-secret`) over all 9 canonical fields (`sequenceNumber`, `previousHash`, `eventType`, `aggregateType`, `aggregateId`, `actorId`, `actorRole`, `payloadSha256`, `occurredAt`) linked to the prior row (`GENESIS_HASH = 64x '0'`).
   - PostgreSQL triggers (`trg_prevent_audit_chain_mutation` `BEFORE UPDATE OR DELETE`, plus `trg_prevent_audit_chain_truncate` `BEFORE TRUNCATE` with session bypass GUCs removed in `V11`) block row mutation/truncation (`insufficient_privilege`) unless disabled by a table owner or superuser.
   - `GET /api/v1/audit/verify-integrity` (`AuditChainService.verifyIntegrity()`) walks the chain in 500-row pages (`EntityManager.clear()` per page) in ascending `sequence_number` order and returns `AuditIntegrityReport` (`CHAIN_VALID` vs `CHAIN_COMPROMISED` with `firstCorruptedSequence`).

## Consequences
- **Positive:** Prevents self-approval and operator identity spoofing at both controller and service boundaries; detects any direct database tampering at the exact corrupted `sequence_number` (`AuditChainTamperIT`); integrates cleanly with live Ops Console verification.
- **Trade-offs:** Transaction-tail advisory locking serializes audit chain appends at commit time under extreme write concurrency (mitigated by placing audit recording at the end of write transactions).

## Code & Migration References
- `src/main/resources/db/migration/V4__init_triage_and_approval_schema.sql` (`adjustment_approvals`), `V16__add_superseded_approval_status.sql` (`SUPERSEDED`)
- `src/main/resources/db/migration/V5__init_audit_chain_schema.sql` & `V11__harden_currency_and_audit_invariants.sql` (`audit_chain_events`, `prevent_audit_chain_mutation`, `trg_prevent_audit_chain_mutation`, `trg_prevent_audit_chain_truncate`)
- `src/main/java/com/ledgerguard/approval/ApprovalController.java`, `ApprovalService.java`
- `src/main/java/com/ledgerguard/audit/AuditChainService.java`, `AuditController.java`, `AuditIntegrityReport.java`
- `src/main/java/com/ledgerguard/shared/SecurityConfig.java`
- `src/test/java/com/ledgerguard/AuditChainTamperIT.java`, `TriageAndMakerCheckerIT.java`
