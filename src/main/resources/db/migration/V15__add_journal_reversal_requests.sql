CREATE TABLE journal_reversal_requests (
    id UUID PRIMARY KEY,
    journal_entry_id UUID NOT NULL REFERENCES journal_entries(id),
    reason TEXT NOT NULL,
    status VARCHAR(24) NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED')),
    requested_by VARCHAR(120) NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    approved_by VARCHAR(120),
    approved_at TIMESTAMPTZ,
    reversal_journal_id UUID REFERENCES journal_entries(id)
);

CREATE UNIQUE INDEX uq_journal_reversal_requests_pending_journal
    ON journal_reversal_requests (journal_entry_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_journal_reversal_requests_status_requested_at
    ON journal_reversal_requests (status, requested_at DESC);

ALTER TABLE journal_entries
    ADD COLUMN reversed_by VARCHAR(120),
    ADD COLUMN reversal_approved_by VARCHAR(120);
