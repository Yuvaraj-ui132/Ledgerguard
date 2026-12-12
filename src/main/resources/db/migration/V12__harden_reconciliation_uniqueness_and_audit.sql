-- LedgerGuard V12: Prevent Concurrent Double-Claim on Reconciled Ledger Journal Entries

DROP INDEX IF EXISTS idx_settlement_items_matched_entry;

CREATE UNIQUE INDEX uq_settlement_items_matched_journal_entry
    ON settlement_items (matched_journal_entry_id)
    WHERE matched_journal_entry_id IS NOT NULL;
