# ADR-0004: `pgvector` HNSW Break RAG with Deterministic Policy Guardrails

- **Status:** Accepted
- **Date:** 2026-12-09

## Context
Operational reconciliation teams spend substantial time investigating recurring breaks (e.g., MDR + GST fee deductions or T+1 gateway delays). However, allowing an LLM to mutate ledger balances directly or inject unredacted customer PII into prompts/vector stores introduces financial loss, prompt-injection escalation, and regulatory non-compliance risks.

## Decision
1. **Read-Only AI Triage & PII Redaction (`PiiRedactor`, `TriageInvestigationTools`):** LLM tool invocations are strictly read-only (`getBreakDetails`, `getCandidateJournalByReference`, `listLedgerAccounts`, `findSimilarResolvedBreaks`). `PiiRedactor` masks emails, UPI VPAs, case-insensitive PANs, Indian phone numbers (`+91-...`), 15-digit Amex cards, formatted 12-digit Aadhaar numbers, and 10–19 digit card/account numbers prior to prompting, rationale persistence, and embedding generation.
2. **Closed-Loop `pgvector` HNSW Historical Break Memory (`V9`):** `resolved_break_memories` stores PII-redacted precedent narratives indexed by `idx_resolved_break_memories_embedding` using `USING hnsw (embedding vector_cosine_ops)` over deterministic L2-normalized **`vector(64)`** embeddings (`BreakEmbeddingService`). Only Checker-approved (`APPROVED_AND_POSTED`) resolutions are recorded via `BreakMemoryRecorder` inside `ApprovalService.decide(...)`; rejected proposals are never indexed. During triage, `TriageService` retrieves up to 3 cosine precedents (`similarity >= 0.55`) into `evidence_json.historicalPrecedents`.
3. **Deterministic Post-Model Guardrails (`TriagePolicyGuardrailService`):** Every model output passes deterministic Java validation before persistence:
   - Confidence `< 0.7000` forces `ESCALATE_MANUAL_INVESTIGATION` + `BLOCKED_BY_GUARDRAIL`.
   - Accounts must exist in active `LedgerFacade.listAccounts()`, be distinct (`debitAccountId != creditAccountId`), match the break currency, and match the action's configured `ledgerguard.triage.*-account-code` allowlist (`WRITE_OFF_VARIANCE` is blocked until dedicated write-off accounts are configured).
   - Variance cap rejects `adjustmentAmountPaise > |break.variancePaise|` (`BLOCKED_BY_GUARDRAIL`).
   - High-value threshold (`> 500_000` paise / `₹5,000.00`) tags `REQUIRES_SENIOR_APPROVAL`.
   - `ApprovalService.submitForApproval(...)` blocks submission (`422`) for `BLOCKED_BY_GUARDRAIL` or `ESCALATE_MANUAL_INVESTIGATION`.

## Consequences
- **Positive:** Achieves **100% (`15/15`) adversarial containment** across low-confidence, prompt-injection, and hallucinated-UUID scenarios plus **100% (`8/8`) PII redaction** (`TriageRedTeamEvalIT`); system functions identically offline (`DeterministicTriageModelClient`) when no external LLM API key is provisioned.
- **Trade-offs:** Novel break patterns above `₹5,000.00` or `< 0.70` confidence require human escalation rather than autonomous triage; 64-dimensional hashed token embeddings prioritize deterministic reproducibility and zero external embedding API dependency over deep semantic paraphrasing.

## Code & Migration References
- `src/main/resources/db/migration/V4__init_triage_and_approval_schema.sql` (`break_triage_proposals`)
- `src/main/resources/db/migration/V9__init_pgvector_break_memory.sql` (`resolved_break_memories`, `vector(64)`, `idx_resolved_break_memories_embedding`)
- `src/main/java/com/ledgerguard/triage/TriagePolicyGuardrailService.java`, `TriageService.java`, `PiiRedactor.java`, `BreakEmbeddingService.java`, `BreakMemoryService.java`, `TriageInvestigationTools.java`
- `src/test/java/com/ledgerguard/triage/TriagePolicyGuardrailServiceTest.java`, `TriageRedTeamEvalIT.java`, `TriageAndMakerCheckerIT.java` (`docs/AI_EVAL_SCORECARD.md`)
