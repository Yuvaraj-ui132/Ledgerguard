-- LedgerGuard V1: Double-Entry Payment Ledger & Transactional Outbox Schema

CREATE TABLE accounts (
    id            UUID         PRIMARY KEY,
    code          VARCHAR(64)  NOT NULL UNIQUE,
    name          VARCHAR(255) NOT NULL,
    account_type  VARCHAR(20)  NOT NULL CHECK (account_type IN ('ASSET', 'LIABILITY', 'REVENUE', 'EXPENSE', 'CLEARING')),
    currency      CHAR(3)      NOT NULL DEFAULT 'INR' CHECK (char_length(trim(currency)) = 3),
    balance_paise BIGINT       NOT NULL DEFAULT 0,
    version       BIGINT       NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE idempotency_keys (
    idempotency_key VARCHAR(128) PRIMARY KEY,
    request_hash    CHAR(64)     NOT NULL,
    response_status INT,
    response_body   JSONB,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE journal_entries (
    id           UUID         PRIMARY KEY,
    reference_id VARCHAR(128) NOT NULL UNIQUE,
    description  TEXT         NOT NULL,
    entry_type   VARCHAR(20)  NOT NULL CHECK (entry_type IN ('PAYMENT', 'SETTLEMENT', 'FEE', 'ADJUSTMENT', 'REVERSAL')),
    status       VARCHAR(20)  NOT NULL CHECK (status IN ('POSTED', 'REVERSED')),
    created_by   VARCHAR(100) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE journal_postings (
    id               UUID        PRIMARY KEY,
    journal_entry_id UUID        NOT NULL REFERENCES journal_entries(id),
    account_id       UUID        NOT NULL REFERENCES accounts(id),
    direction        VARCHAR(6)  NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_paise     BIGINT      NOT NULL CHECK (amount_paise > 0),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_journal_postings_entry_id ON journal_postings (journal_entry_id);
CREATE INDEX idx_journal_postings_account_id ON journal_postings (account_id);

-- Enforce double-entry zero-sum invariant and minimum posting count (>= 2) at transaction commit.
CREATE OR REPLACE FUNCTION verify_journal_entry_balance(p_entry_id UUID)
RETURNS VOID AS $$
DECLARE
    v_posting_count BIGINT;
    v_debit_total   BIGINT;
    v_credit_total  BIGINT;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM journal_entries WHERE id = p_entry_id) THEN
        RETURN;
    END IF;

    SELECT
        COUNT(*),
        COALESCE(SUM(CASE WHEN direction = 'DEBIT'  THEN amount_paise ELSE 0 END), 0),
        COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_paise ELSE 0 END), 0)
    INTO v_posting_count, v_debit_total, v_credit_total
    FROM journal_postings
    WHERE journal_entry_id = p_entry_id;

    IF v_posting_count < 2 THEN
        RAISE EXCEPTION 'Ledger invariant violation for journal_entry %: requires at least 2 postings, found %',
            p_entry_id, v_posting_count
            USING ERRCODE = 'check_violation';
    END IF;

    IF v_debit_total <> v_credit_total THEN
        RAISE EXCEPTION 'Ledger zero-sum invariant violation for journal_entry %: SUM(DEBIT)=% != SUM(CREDIT)=%',
            p_entry_id, v_debit_total, v_credit_total
            USING ERRCODE = 'check_violation';
    END IF;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION enforce_journal_entry_balance()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP IN ('INSERT', 'UPDATE') THEN
        PERFORM verify_journal_entry_balance(NEW.journal_entry_id);
    END IF;

    IF TG_OP = 'DELETE' OR (TG_OP = 'UPDATE' AND OLD.journal_entry_id IS DISTINCT FROM NEW.journal_entry_id) THEN
        PERFORM verify_journal_entry_balance(OLD.journal_entry_id);
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_enforce_journal_entry_balance
    AFTER INSERT OR UPDATE OR DELETE ON journal_postings
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION enforce_journal_entry_balance();

CREATE TABLE outbox_events (
    id              UUID        PRIMARY KEY,
    aggregate_type  VARCHAR(64) NOT NULL,
    aggregate_id    UUID        NOT NULL,
    event_type      VARCHAR(64) NOT NULL,
    payload         JSONB       NOT NULL,
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'DEAD_LETTER')),
    retry_count     INT         NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_outbox_events_pending_relay
    ON outbox_events (next_attempt_at)
    WHERE status = 'PENDING';
