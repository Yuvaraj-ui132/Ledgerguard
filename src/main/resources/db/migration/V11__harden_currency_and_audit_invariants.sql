-- LedgerGuard V11: Enforce Cross-Currency Ledger Consistency and Remove Audit Bypass Backdoor

ALTER TABLE journal_entries
    ADD COLUMN currency CHAR(3) NOT NULL DEFAULT 'INR'
    CHECK (char_length(trim(currency)) = 3);

ALTER TABLE journal_postings
    ADD COLUMN currency CHAR(3) NOT NULL DEFAULT 'INR'
    CHECK (char_length(trim(currency)) = 3);

UPDATE journal_postings jp
SET currency = a.currency
FROM accounts a
WHERE a.id = jp.account_id
  AND upper(trim(jp.currency)) <> upper(trim(a.currency));

UPDATE journal_entries je
SET currency = jp.currency
FROM journal_postings jp
WHERE jp.journal_entry_id = je.id
  AND upper(trim(je.currency)) <> upper(trim(jp.currency));

CREATE OR REPLACE FUNCTION enforce_journal_currency_consistency()
RETURNS TRIGGER AS $$
DECLARE
    v_entry_currency   CHAR(3);
    v_account_currency CHAR(3);
BEGIN
    SELECT currency INTO v_entry_currency
    FROM journal_entries
    WHERE id = NEW.journal_entry_id;

    IF v_entry_currency IS NULL THEN
        RETURN NULL;
    END IF;

    SELECT currency INTO v_account_currency
    FROM accounts
    WHERE id = NEW.account_id;

    IF upper(trim(NEW.currency)) <> upper(trim(v_entry_currency)) THEN
        RAISE EXCEPTION 'Currency invariant violation for journal_entry %: posting currency % does not match journal currency %',
            NEW.journal_entry_id, trim(NEW.currency), trim(v_entry_currency)
            USING ERRCODE = 'check_violation';
    END IF;

    IF v_account_currency IS NOT NULL AND upper(trim(NEW.currency)) <> upper(trim(v_account_currency)) THEN
        RAISE EXCEPTION 'Currency invariant violation for account %: posting currency % does not match account currency %',
            NEW.account_id, trim(NEW.currency), trim(v_account_currency)
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_enforce_journal_currency_consistency
    AFTER INSERT OR UPDATE ON journal_postings
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION enforce_journal_currency_consistency();

CREATE OR REPLACE FUNCTION enforce_journal_entry_currency_update()
RETURNS TRIGGER AS $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM journal_postings jp
        WHERE jp.journal_entry_id = NEW.id
          AND upper(trim(jp.currency)) <> upper(trim(NEW.currency))
    ) THEN
        RAISE EXCEPTION 'Currency invariant violation for journal_entry %: journal currency % does not match existing postings',
            NEW.id, trim(NEW.currency)
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_enforce_journal_entry_currency_update
    AFTER UPDATE OF currency ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION enforce_journal_entry_currency_update();

-- Remove session GUC backdoor from V5 trigger function and also block TRUNCATE statements.
CREATE OR REPLACE FUNCTION prevent_audit_chain_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'audit_chain_events is append-only; % operations are forbidden', TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_prevent_audit_chain_truncate ON audit_chain_events;
CREATE TRIGGER trg_prevent_audit_chain_truncate
    BEFORE TRUNCATE ON audit_chain_events
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_audit_chain_mutation();
