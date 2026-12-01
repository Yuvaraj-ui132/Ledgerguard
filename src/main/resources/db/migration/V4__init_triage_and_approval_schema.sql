-- LedgerGuard V4: Guardrailed AI Break Triage Proposals & Maker-Checker Approval Workflow

CREATE TABLE break_triage_proposals (
    id                      UUID          PRIMARY KEY,
    break_id                UUID          NOT NULL REFERENCES reconciliation_breaks(id),
    proposed_action         VARCHAR(48)   NOT NULL CHECK (proposed_action IN (
        'POST_FEE_ADJUSTMENT',
        'POST_UNMATCHED_SETTLEMENT_CREDIT',
        'WRITE_OFF_VARIANCE',
        'ESCALATE_MANUAL_INVESTIGATION'
    )),
    debit_account_id        UUID,
    credit_account_id       UUID,
    adjustment_amount_paise BIGINT        NOT NULL CHECK (adjustment_amount_paise >= 0),
    confidence_score        NUMERIC(5, 4) NOT NULL,
    rationale               TEXT          NOT NULL,
    evidence_json           JSONB         NOT NULL,
    guardrail_status        VARCHAR(32)   NOT NULL CHECK (guardrail_status IN (
        'PASSED',
        'REQUIRES_SENIOR_APPROVAL',
        'BLOCKED_BY_GUARDRAIL'
    )),
    guardrail_notes         TEXT,
    model_id                VARCHAR(64)   NOT NULL,
    prompt_version          VARCHAR(32)   NOT NULL,
    latency_ms              INT           NOT NULL,
    created_at              TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_break_triage_proposals_break_id
    ON break_triage_proposals (break_id);

CREATE TABLE adjustment_approvals (
    id                      UUID         PRIMARY KEY,
    proposal_id             UUID         NOT NULL UNIQUE REFERENCES break_triage_proposals(id),
    break_id                UUID         NOT NULL REFERENCES reconciliation_breaks(id),
    maker_user_id           VARCHAR(100) NOT NULL,
    maker_comment           TEXT,
    checker_user_id         VARCHAR(100),
    checker_comment         TEXT,
    status                  VARCHAR(32)  NOT NULL CHECK (status IN (
        'PENDING_CHECKER',
        'APPROVED_AND_POSTED',
        'REJECTED'
    )),
    posted_journal_entry_id UUID,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    decided_at              TIMESTAMPTZ
);

CREATE INDEX idx_adjustment_approvals_status
    ON adjustment_approvals (status);

CREATE INDEX idx_adjustment_approvals_break_id
    ON adjustment_approvals (break_id);
