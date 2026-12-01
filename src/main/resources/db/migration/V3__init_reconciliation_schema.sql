-- LedgerGuard V3: 3-Pass Settlement Reconciliation & Break Tracking Schema

CREATE TABLE settlement_batches (
    id                         UUID         PRIMARY KEY,
    batch_reference            VARCHAR(128) NOT NULL UNIQUE,
    source_provider            VARCHAR(64)  NOT NULL,
    file_sha256                CHAR(64)     NOT NULL UNIQUE,
    status                     VARCHAR(24)  NOT NULL CHECK (status IN ('UPLOADED', 'PROCESSING', 'COMPLETED', 'FAILED')),
    total_rows                 INT          NOT NULL DEFAULT 0,
    matched_exact_count        INT          NOT NULL DEFAULT 0,
    matched_fee_adjusted_count INT          NOT NULL DEFAULT 0,
    matched_fuzzy_count        INT          NOT NULL DEFAULT 0,
    break_count                INT          NOT NULL DEFAULT 0,
    uploaded_by                VARCHAR(100) NOT NULL,
    created_at                 TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    completed_at               TIMESTAMPTZ
);

CREATE TABLE settlement_items (
    id                       UUID          PRIMARY KEY,
    batch_id                 UUID          NOT NULL REFERENCES settlement_batches(id),
    row_number               INT           NOT NULL,
    external_reference       VARCHAR(128)  NOT NULL,
    settled_amount_paise     BIGINT        NOT NULL,
    reported_fee_paise       BIGINT        NOT NULL DEFAULT 0,
    currency                 CHAR(3)       NOT NULL DEFAULT 'INR' CHECK (char_length(trim(currency)) = 3),
    settled_at               TIMESTAMPTZ   NOT NULL,
    raw_narration            TEXT          NOT NULL,
    match_status             VARCHAR(32)   NOT NULL CHECK (match_status IN ('UNMATCHED', 'MATCHED_EXACT', 'MATCHED_FEE_ADJUSTED', 'MATCHED_FUZZY_WINDOW', 'BREAK')),
    matched_journal_entry_id UUID,
    match_confidence         NUMERIC(5, 4) NOT NULL DEFAULT 0.0000,
    match_notes              TEXT
);

CREATE INDEX idx_settlement_items_batch_id
    ON settlement_items (batch_id);

CREATE INDEX idx_settlement_items_matched_entry
    ON settlement_items (matched_journal_entry_id)
    WHERE matched_journal_entry_id IS NOT NULL;

CREATE INDEX idx_settlement_items_matched_ext_ref
    ON settlement_items (LOWER(TRIM(external_reference)))
    WHERE match_status IN ('MATCHED_EXACT', 'MATCHED_FEE_ADJUSTED', 'MATCHED_FUZZY_WINDOW');

CREATE TABLE reconciliation_breaks (
    id                         UUID        PRIMARY KEY,
    batch_id                   UUID        NOT NULL REFERENCES settlement_batches(id),
    settlement_item_id         UUID        NOT NULL UNIQUE REFERENCES settlement_items(id),
    candidate_journal_entry_id UUID,
    break_reason               VARCHAR(48) NOT NULL CHECK (break_reason IN ('MISSING_INTERNAL_ENTRY', 'AMOUNT_MISMATCH_BEYOND_TOLERANCE', 'DUPLICATE_SETTLEMENT', 'TIMESTAMP_OUT_OF_WINDOW')),
    variance_paise             BIGINT      NOT NULL,
    status                     VARCHAR(32) NOT NULL CHECK (status IN ('OPEN', 'AI_TRIAGED', 'PENDING_APPROVAL', 'RESOLVED', 'DISMISSED')),
    created_at                 TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    resolved_at                TIMESTAMPTZ
);

CREATE INDEX idx_reconciliation_breaks_status
    ON reconciliation_breaks (status);

CREATE INDEX idx_reconciliation_breaks_batch_id
    ON reconciliation_breaks (batch_id);
