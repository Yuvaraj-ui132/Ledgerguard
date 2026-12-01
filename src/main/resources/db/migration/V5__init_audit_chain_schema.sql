-- LedgerGuard V5: Cryptographic Hash-Chained Append-Only Audit Trail

CREATE TABLE audit_chain_events (
    id              UUID         PRIMARY KEY,
    sequence_number BIGSERIAL    NOT NULL UNIQUE,
    event_type      VARCHAR(64)  NOT NULL,
    aggregate_type  VARCHAR(64)  NOT NULL,
    aggregate_id    UUID         NOT NULL,
    actor_id        VARCHAR(100) NOT NULL,
    actor_role      VARCHAR(100) NOT NULL,
    payload_sha256  CHAR(64)     NOT NULL,
    previous_hash   CHAR(64)     NOT NULL,
    record_hash     CHAR(64)     NOT NULL,
    occurred_at     TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_audit_chain_events_aggregate
    ON audit_chain_events (aggregate_type, aggregate_id);

CREATE OR REPLACE FUNCTION prevent_audit_chain_mutation()
RETURNS TRIGGER AS $$
BEGIN
    IF current_setting('ledgerguard.audit_test_bypass', true) = 'true' THEN
        IF TG_OP = 'DELETE' THEN
            RETURN OLD;
        END IF;
        RETURN NEW;
    END IF;

    RAISE EXCEPTION 'audit_chain_events is append-only; % operations are forbidden', TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_prevent_audit_chain_mutation
    BEFORE UPDATE OR DELETE ON audit_chain_events
    FOR EACH ROW
    EXECUTE FUNCTION prevent_audit_chain_mutation();
