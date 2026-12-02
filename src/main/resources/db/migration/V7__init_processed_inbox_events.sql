CREATE TABLE processed_inbox_events (
    event_id UUID PRIMARY KEY,
    consumer_group VARCHAR(100) NOT NULL,
    event_type VARCHAR(100) NOT NULL,
    aggregate_id UUID NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_processed_inbox_events_aggregate_id
    ON processed_inbox_events (aggregate_id);

ALTER TABLE outbox_events
    ADD COLUMN last_error TEXT;
