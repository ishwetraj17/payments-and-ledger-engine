-- =============================================================================
-- V97: Row-Level Security Expansion
-- =============================================================================
-- V67 applied RLS to the four most critical merchant-scoped tables:
--   customers, subscriptions_v2, invoices, payment_intents_v2
--
-- This migration expands RLS to the remaining high-priority tables that contain
-- merchant_id and handle sensitive financial / audit data.
--
-- The exact same policy pattern from V67 is used:
--   USING (merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::BIGINT)
--   WITH CHECK (same)
--
-- NULLIF(..., '') returns NULL when the session variable is empty string,
-- making the USING clause evaluate to (merchant_id = NULL) which is always
-- NULL (false in boolean context) → 0 rows.  This is the safe default for
-- unset context.  Background jobs that need cross-tenant access must use a
-- BYPASSRLS role.
--
-- =============================================================================
-- TABLES STILL WITHOUT RLS (intentional — no tenant scope):
--   - partition_management_log  : platform metadata, no merchant_id
--   - idempotency_keys          : merchant_id is VARCHAR (tenant prefix embedded
--                                 in the key composite PK), no BIGINT column
--                                 suitable for the standard RLS policy
--   - topology_events           : infrastructure events, no merchant scope
--   - saga_executions           : saga log; merchant_id nullable; background jobs
--                                 need full visibility for monitoring
--   - saga_steps                : saga log; no direct merchant_id column
--   - dead_letter_messages      : ops table; DLQ ops service needs cross-tenant
--                                 access for investigation and requeue
--   - ops_timeline_events       : platform ops log, no merchant_id
--   - credentials               : platform-level secret store, no merchant scope
-- =============================================================================

-- 4a. outbox_events
-- V29 added merchant_id to outbox_events. High-sensitivity: contains business
-- event payloads including payment data. Tenant isolation prevents cross-merchant
-- event leakage via any future read path that bypasses the service layer.
ALTER TABLE outbox_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE outbox_events FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS rls_outbox_events_merchant_isolation ON outbox_events;
CREATE POLICY rls_outbox_events_merchant_isolation ON outbox_events
    AS PERMISSIVE
    FOR ALL
    TO PUBLIC
    USING (
        merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::BIGINT
    )
    WITH CHECK (
        merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::BIGINT
    );

-- 4b. domain_events
-- V29 added merchant_id to domain_events. Append-only event store; RLS enforces
-- that event replay queries are scoped to the correct tenant.
ALTER TABLE domain_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE domain_events FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS rls_domain_events_merchant_isolation ON domain_events;
CREATE POLICY rls_domain_events_merchant_isolation ON domain_events
    AS PERMISSIVE
    FOR ALL
    TO PUBLIC
    USING (
        merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::BIGINT
    )
    WITH CHECK (
        merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::BIGINT
    );

-- 4c. audit_entries
-- V50/V68 audit_entries table has merchant_id. Compliance-critical: RLS ensures
-- that audit queries (e.g. GET /audit?merchantId=X) cannot accidentally expose
-- audit records of another tenant if the RLS context is set.
ALTER TABLE audit_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_entries FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS rls_audit_entries_merchant_isolation ON audit_entries;
CREATE POLICY rls_audit_entries_merchant_isolation ON audit_entries
    AS PERMISSIVE
    FOR ALL
    TO PUBLIC
    USING (
        merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::BIGINT
    )
    WITH CHECK (
        merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::BIGINT
    );
