-- LedgerGuard V14: Permit EQUITY account classification and idempotently disambiguate case-colliding reference_id rows

ALTER TABLE accounts DROP CONSTRAINT IF EXISTS accounts_account_type_check;
ALTER TABLE accounts ADD CONSTRAINT accounts_account_type_check
    CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE', 'CLEARING'));

DO $$
BEGIN
    WITH ranked AS (
        SELECT id,
               reference_id,
               ROW_NUMBER() OVER (
                   PARTITION BY LOWER(reference_id)
                   ORDER BY created_at ASC, id ASC
               ) AS rn
        FROM journal_entries
    )
    UPDATE journal_entries je
    SET reference_id = LEFT(je.reference_id, 119) || '-' || LEFT(je.id::text, 8)
    FROM ranked r
    WHERE je.id = r.id
      AND r.rn > 1;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS uq_journal_entries_reference_id_lower
    ON journal_entries (LOWER(reference_id));
