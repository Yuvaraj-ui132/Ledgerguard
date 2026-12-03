-- LedgerGuard V9: pgvector Extension and Resolved Break Precedent Memory Store

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE resolved_break_memories (
    id                 UUID        PRIMARY KEY,
    break_id           UUID        NOT NULL UNIQUE REFERENCES reconciliation_breaks(id),
    provider           VARCHAR(64) NOT NULL,
    break_reason       VARCHAR(64) NOT NULL,
    normalized_pattern TEXT        NOT NULL,
    approved_action    VARCHAR(64) NOT NULL,
    debit_account_id   UUID        NULL,
    credit_account_id  UUID        NULL,
    rationale          TEXT        NOT NULL,
    embedding          vector(64)  NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_resolved_break_memories_embedding
    ON resolved_break_memories USING hnsw (embedding vector_cosine_ops);
