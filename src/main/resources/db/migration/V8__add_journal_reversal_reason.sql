-- LedgerGuard V8: Explicit Journal Reversal Reason Audit Column

ALTER TABLE journal_entries
    ADD COLUMN reversal_reason TEXT;
