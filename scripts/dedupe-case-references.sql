-- One-off pre-upgrade cleanup script for legacy pre-V13 databases that may contain case-colliding
-- journal_entries.reference_id values. Run once BEFORE applying Flyway V13 on legacy schemas.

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
