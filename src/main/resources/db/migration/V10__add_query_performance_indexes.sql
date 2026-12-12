-- LedgerGuard V10: Query Lookup & Pagination Performance Indexes

CREATE INDEX IF NOT EXISTS idx_journal_entries_type_status_created_at
    ON journal_entries (entry_type, status, created_at ASC);

CREATE INDEX IF NOT EXISTS idx_journal_entries_created_at_desc
    ON journal_entries (created_at DESC);

CREATE INDEX IF NOT EXISTS idx_journal_entries_lower_ref
    ON journal_entries (LOWER(reference_id));

CREATE INDEX IF NOT EXISTS idx_outbox_events_status_next_attempt
    ON outbox_events (status, next_attempt_at ASC);

CREATE INDEX IF NOT EXISTS idx_outbox_events_status_created_desc
    ON outbox_events (status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_reconciliation_breaks_status_created_desc
    ON reconciliation_breaks (status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_adjustment_approvals_status_created_desc
    ON adjustment_approvals (status, created_at DESC);
