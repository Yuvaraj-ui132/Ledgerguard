-- LedgerGuard V6: Immutable Contra-Entry Journal Reversal Link

ALTER TABLE journal_entries
    ADD COLUMN reversed_journal_id UUID UNIQUE REFERENCES journal_entries(id);
