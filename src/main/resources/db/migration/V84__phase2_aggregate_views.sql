-- =============================================================================
-- V84: Phase 2 — Aggregate Materialized Views
-- =============================================================================
-- These views pre-compute expensive cross-table aggregates that are read on
-- every admin dashboard load, avoiding repeated full-table scans at query time.
--
-- Refresh is driven by MaterializedViewRefreshScheduler (every 15 minutes via
-- SCHEDULER pool). The views tolerate up to 15 minutes of staleness because
-- they are dashboard/reporting-only — no financial decisions are made from them.
-- =============================================================================

-- ── 1. Merchant revenue summary ───────────────────────────────────────────────
-- Aggregates settled payment totals per merchant.  Refreshed every 15 min.
CREATE MATERIALIZED VIEW IF NOT EXISTS mv_merchant_revenue_summary AS
SELECT
    pi.merchant_id,
    COUNT(*)                          AS payment_count,
    SUM(pi.amount)                    AS gross_revenue,
    SUM(CASE WHEN pa.status = 'SUCCEEDED' THEN pi.amount ELSE 0 END) AS net_revenue,
    MAX(pa.created_at)                AS last_payment_at
FROM payment_intents pi
JOIN payment_attempts pa ON pa.payment_intent_id = pi.id
WHERE pa.status = 'SUCCEEDED'
GROUP BY pi.merchant_id
WITH NO DATA;

CREATE UNIQUE INDEX IF NOT EXISTS mv_merchant_revenue_summary_pk
    ON mv_merchant_revenue_summary (merchant_id);

-- ── 2. Subscription cohort summary ──────────────────────────────────────────
-- Counts active, cancelled, and paused subscriptions per plan.
CREATE MATERIALIZED VIEW IF NOT EXISTS mv_subscription_cohort_summary AS
SELECT
    plan_id,
    COUNT(*)                                    AS total_count,
    COUNT(*) FILTER (WHERE status = 'ACTIVE')   AS active_count,
    COUNT(*) FILTER (WHERE status = 'CANCELLED') AS cancelled_count,
    COUNT(*) FILTER (WHERE status = 'PAUSED')   AS paused_count
FROM subscriptions
GROUP BY plan_id
WITH NO DATA;

CREATE UNIQUE INDEX IF NOT EXISTS mv_subscription_cohort_summary_pk
    ON mv_subscription_cohort_summary (plan_id);

-- ── 3. Outbox health summary ─────────────────────────────────────────────────
-- Status distribution of outbox_events — used by health dashboard.
CREATE MATERIALIZED VIEW IF NOT EXISTS mv_outbox_status_summary AS
SELECT
    status,
    COUNT(*) AS event_count,
    MAX(created_at) AS newest_at,
    MIN(created_at) AS oldest_at
FROM outbox_events
GROUP BY status
WITH NO DATA;

CREATE UNIQUE INDEX IF NOT EXISTS mv_outbox_status_summary_pk
    ON mv_outbox_status_summary (status);
