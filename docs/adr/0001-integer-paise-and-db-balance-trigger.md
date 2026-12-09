# ADR-0001: Integer Paise Representation & Deferred PostgreSQL Balance Trigger

- **Status:** Accepted
- **Date:** 2026-12-09

## Context
Financial systems suffer silent penny/paise drift when storing amounts in binary floating-point types (`DOUBLE PRECISION` / `FLOAT`), and application-only balance validation can be bypassed by direct SQL writes, ORM partial flushes, or bugs in new modules. Moreover, mutating existing `POSTED` journal entries destroys accounting auditability.

## Decision
1. **Exact Integer Minor Units (`BIGINT` Paise):** Every monetary balance and posting leg (`accounts.balance_paise`, `journal_postings.amount_paise`) is persisted as signed/strictly-positive `BIGINT` minor units (`1 INR = 100 paise`), checked in SQL (`CHECK (amount_paise > 0)`) and arithmetic-overflow-safe Java (`Math.addExact`).
2. **Deferred Database Zero-Sum Invariant (`trg_enforce_journal_entry_balance`):** `V1__init_double_entry_ledger.sql` defines a `DEFERRABLE INITIALLY DEFERRED` PostgreSQL `CONSTRAINT TRIGGER` (`AFTER INSERT OR UPDATE OR DELETE ON journal_postings`) executing `verify_journal_entry_balance(UUID)` at `COMMIT`. Any journal entry with fewer than 2 posting legs or `SUM(DEBIT) <> SUM(CREDIT)` raises `check_violation` and aborts the transaction—even if Java checks were skipped.
3. **Normal-Balance Overdraft Guard & Immutable Contra-Entry Reversals:** `LedgerService` enforces `ASSET`/`EXPENSE` debit-normal vs `LIABILITY`/`REVENUE`/`CLEARING` credit-normal signed deltas (`AccountType.isDebitNormal()`), rejects negative `ASSET` balances (`InsufficientFundsException` -> `422`) unless `accounts.allow_overdraft = true` (`V2`), and implements reversals (`reverseJournal`) as append-only `REVERSAL` journals linked via `journal_entries.reversed_journal_id` (`V6`) and `reversal_reason` (`V8`).

## Consequences
- **Positive:** Zero floating-point rounding drift; double-entry zero-sum invariant guaranteed at PostgreSQL `COMMIT` time regardless of application layer path; full historical lineage preserved across contra-entry reversals.
- **Trade-offs:** Multi-leg writes must persist both `DEBIT` and `CREDIT` rows within the same transaction before commit; currency display conversion (`paise -> INR`) shifts to presentation/API consumers; fractional sub-paise pricing requires schema extension.

## Code & Migration References
- `src/main/resources/db/migration/V1__init_double_entry_ledger.sql` (`accounts`, `journal_entries`, `journal_postings`, `verify_journal_entry_balance`, `trg_enforce_journal_entry_balance`)
- `src/main/resources/db/migration/V2__add_account_overdraft_flag.sql` (`accounts.allow_overdraft`)
- `src/main/resources/db/migration/V6__add_journal_reversal_link.sql` (`reversed_journal_id`)
- `src/main/resources/db/migration/V8__add_journal_reversal_reason.sql` (`reversal_reason`)
- `src/main/java/com/ledgerguard/ledger/LedgerService.java`, `AccountType.java`, `InsufficientFundsException.java`
- `src/test/java/com/ledgerguard/LedgerSchemaInvariantIT.java`, `JournalReversalIT.java`
