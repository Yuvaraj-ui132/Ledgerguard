-- LedgerGuard V13: Enforce Append-Only Ledger Postings, Immutable Journal History, and Case-Insensitive Reference Uniqueness

-- 1. Enforce case-insensitive uniqueness on journal_entries.reference_id
CREATE UNIQUE INDEX uq_journal_entries_reference_id_lower
    ON journal_entries (LOWER(reference_id));

-- 2. Block all UPDATE, DELETE, and TRUNCATE operations on journal_postings
CREATE OR REPLACE FUNCTION prevent_journal_postings_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'journal_postings is append-only; % operations are forbidden', TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_prevent_journal_postings_mutation ON journal_postings;
CREATE TRIGGER trg_prevent_journal_postings_mutation
    BEFORE UPDATE OR DELETE ON journal_postings
    FOR EACH ROW
    EXECUTE FUNCTION prevent_journal_postings_mutation();

DROP TRIGGER IF EXISTS trg_prevent_journal_postings_truncate ON journal_postings;
CREATE TRIGGER trg_prevent_journal_postings_truncate
    BEFORE TRUNCATE ON journal_postings
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_journal_postings_mutation();

-- 3. Block DELETE/TRUNCATE on journal_entries and permit UPDATE strictly for POSTED -> REVERSED status transition
CREATE OR REPLACE FUNCTION prevent_journal_entries_mutation()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'journal_entries is immutable; DELETE operations are forbidden'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    IF OLD.status = 'POSTED'
       AND NEW.status = 'REVERSED'
       AND NEW.id IS NOT DISTINCT FROM OLD.id
       AND NEW.reference_id IS NOT DISTINCT FROM OLD.reference_id
       AND NEW.description IS NOT DISTINCT FROM OLD.description
       AND NEW.entry_type IS NOT DISTINCT FROM OLD.entry_type
       AND NEW.currency IS NOT DISTINCT FROM OLD.currency
       AND NEW.reversed_journal_id IS NOT DISTINCT FROM OLD.reversed_journal_id
       AND NEW.reversal_reason IS NOT DISTINCT FROM OLD.reversal_reason
       AND NEW.created_by IS NOT DISTINCT FROM OLD.created_by
       AND NEW.created_at IS NOT DISTINCT FROM OLD.created_at THEN
        RETURN NEW;
    END IF;

    RAISE EXCEPTION 'journal_entries is immutable; only status transition POSTED -> REVERSED is permitted'
        USING ERRCODE = 'insufficient_privilege';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_prevent_journal_entries_mutation ON journal_entries;
CREATE TRIGGER trg_prevent_journal_entries_mutation
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW
    EXECUTE FUNCTION prevent_journal_entries_mutation();

CREATE OR REPLACE FUNCTION prevent_journal_entries_truncate()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'journal_entries is immutable; TRUNCATE operations are forbidden'
        USING ERRCODE = 'insufficient_privilege';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_prevent_journal_entries_truncate ON journal_entries;
CREATE TRIGGER trg_prevent_journal_entries_truncate
    BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_journal_entries_truncate();
