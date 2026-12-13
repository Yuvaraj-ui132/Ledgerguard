-- Allow SUPERSEDED status when a posted adjustment journal is subsequently reversed
DO $$
DECLARE
    constraint_name TEXT;
BEGIN
    SELECT c.conname
    INTO constraint_name
    FROM pg_constraint c
    WHERE c.conrelid = 'adjustment_approvals'::regclass
      AND c.contype = 'c'
      AND pg_get_constraintdef(c.oid) ILIKE '%status%'
    LIMIT 1;

    IF constraint_name IS NOT NULL THEN
        EXECUTE format('ALTER TABLE adjustment_approvals DROP CONSTRAINT %I', constraint_name);
    END IF;
END $$;

ALTER TABLE adjustment_approvals
    ADD CONSTRAINT chk_adjustment_approvals_status
        CHECK (status IN ('PENDING_CHECKER', 'APPROVED_AND_POSTED', 'REJECTED', 'SUPERSEDED'));
