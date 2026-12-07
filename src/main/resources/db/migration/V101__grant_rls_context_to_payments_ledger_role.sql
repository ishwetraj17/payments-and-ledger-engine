-- V67 granted this privilege to the previous application role. Keep migration
-- history immutable and grant the same privilege to the renamed local role.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'payments_ledger_app') THEN
        EXECUTE 'GRANT SET ON PARAMETER app.current_merchant_id TO payments_ledger_app';
    END IF;
END $$;
