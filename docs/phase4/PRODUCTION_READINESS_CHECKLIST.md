# Production Readiness Checklist — FirstClub Payments & Ledger Engine

## How to Use

Work through each section before promoting a build to production. Each item must be **PASS**, **N/A** (with justification), or have an open tracking ticket. Do not ship with unacknowledged **FAIL** items in sections marked `[BLOCKING]`.

---

## 1. Schema & Data Migrations `[BLOCKING]`

- [ ] All Flyway migrations applied in order without `out-of-order` errors in target schema
- [ ] `flyway_schema_history` shows no **FAILED** rows (`SELECT * FROM flyway_schema_history WHERE success = false`)
- [ ] V94 (`replay_audit_log`) and V95 (`replay_executions` index) applied
- [ ] No column renames, type changes, or index drops that require a multi-step deploy window
- [ ] Rollback DDL exists for every migration that cannot be automatically reverted
- [ ] Tenant RLS policies active on all tenant-scoped tables (`SELECT tablename, rowsecurity FROM pg_tables WHERE schemaname='public' AND rowsecurity=true`)

---

## 2. Configuration Validation `[BLOCKING]`

- [ ] `StartupInvariantValidator` passes at `ApplicationReadyEvent` (check `[STARTUP-INVARIANT]` log lines — must show no FATAL)
- [ ] All `${app.*}` properties resolved — no `Could not resolve placeholder` errors in startup log
- [ ] `spring.datasource.hikari.maximum-pool-size` set per pool: `api=20`, `scheduler=5`, `outbox=10`, `reconciliation=5`
- [ ] `app.outbox.poll-interval-ms` matches expected throughput (default 1000 ms)
- [ ] `app.replay.stuck-threshold-hours` set to 4 (or documented deviation)
- [ ] `app.replica.lag-threshold-seconds` set (default 30)
- [ ] `app.replica.hysteresis-count` set to 3
- [ ] JWT signing key / JWKS URI configured and reachable from app host
- [ ] Feature flags seeded in DB (`feature_flags` table) — confirm `OUTBOX_POLLER_ENABLED=true` for first deployment

---

## 3. Database `[BLOCKING]`

- [ ] Primary PostgreSQL instance reachable from app host
- [ ] Read replica configured (if `app.replica.enabled=true`)
- [ ] Connection pool smoke test: run `SELECT 1` on all 4 HikariCP pools at startup (logged by `StartupInvariantValidator`)
- [ ] `pg_stat_replication` on primary shows replica lag < 30 s
- [ ] Autovacuum enabled; no tables with `n_dead_tup > 1_000_000` (`SELECT relname, n_dead_tup FROM pg_stat_user_tables ORDER BY n_dead_tup DESC LIMIT 10`)
- [ ] Indexes for hot query paths exist (replay_executions.status, outbox_events.status+created_at, ledger_entries.account_id+created_at)
- [ ] Statement timeout set: `ALTER ROLE app_user SET statement_timeout = '30s'`

---

## 4. Outbox Pipeline `[BLOCKING]`

- [ ] OutboxPoller starts and logs `[OUTBOX] poll cycle` within 10 s of startup
- [ ] `outbox_stuck_count` gauge reports 0 at startup (no pre-existing stuck events)
- [ ] DualDeliveryCoordinator mode confirmed in logs: `POLLING_ONLY` / `KAFKA_ONLY` / `DUAL`
- [ ] At least one end-to-end publish+consume test executed in staging (create payment → verify downstream event received)
- [ ] DLQ depth = 0 before go-live (`SELECT COUNT(*) FROM dead_letter_queue`)

---

## 5. Replay Pipeline

- [ ] `replay_executions` table empty or all rows in terminal state (DONE/FAILED/CANCELLED)
- [ ] No RUNNING executions older than 4 h (`SELECT id, started_at FROM replay_executions WHERE status='RUNNING' AND started_at < NOW() - INTERVAL '4 hours'`)
- [ ] StuckReplayRecoveryScheduler scheduled and logging startup delay message
- [ ] Replay API endpoints return 403 for unauthenticated requests
- [ ] Admin-role endpoint `POST /api/v2/admin/replay` tested with valid JWT

---

## 6. Security `[BLOCKING]`

- [ ] All admin endpoints require `ROLE_ADMIN` (`@PreAuthorize("hasRole('ADMIN')")` verified by `AdminSecurityIntegrationTest`)
- [ ] JWT validation rejects expired tokens, wrong issuer, wrong audience
- [ ] RLS active — cross-tenant query returns 0 rows (`SET app.current_merchant_id = 'tenant_A'; SELECT COUNT(*) FROM ledger_entries WHERE merchant_id = 'tenant_B'` → 0)
- [ ] Rate limiting active on replay and bulk-replay endpoints
- [ ] No secrets in application.yml committed to source control (use environment variables or secrets manager)
- [ ] HTTPS enforced in production (TLS termination at load balancer or app level)

---

## 7. Observability `[BLOCKING]`

- [ ] `/actuator/prometheus` endpoint accessible from Prometheus scrape host
- [ ] Grafana datasource connected to Prometheus
- [ ] `firstclub-phase4-ops-dashboard.json` imported and panels loading data
- [ ] All 21 alert rules from `alerting-rules.yml` imported (verify in Grafana Alerting → Rules)
- [ ] `replay_active` gauge visible in Prometheus (`replay_active` metric query returns a value)
- [ ] `outbox_stuck_age_seconds` metric visible
- [ ] `dlq_total_entries` metric visible
- [ ] PagerDuty / Slack notification channel configured for `severity=critical` alerts
- [ ] Distributed tracing (OpenTelemetry / Zipkin) exporter configured and traces visible

---

## 8. Load & Performance

- [ ] k6 smoke test (`k6 run k6/smoke-test.js`) passes with < 1% error rate
- [ ] `hikaricp_connections_active / hikaricp_connections_max < 0.7` under smoke load
- [ ] JVM heap stays below 80% under smoke load
- [ ] P99 API latency < 2 s under smoke load
- [ ] Outbox backlog clears within 5 s after smoke test ends

---

## 9. Operational Readiness

- [ ] DISASTER_RECOVERY_RUNBOOK.md reviewed and accessible to on-call
- [ ] INCIDENT_RESPONSE_RUNBOOK.md reviewed and accessible to on-call
- [ ] OPERATOR_QUICK_REFERENCE.md printed/bookmarked for on-call
- [ ] On-call rotation set up in PagerDuty
- [ ] Rollback procedure tested in staging (deploy previous version, verify outbox resumes)
- [ ] DB backup verified: `pg_dump` of staging restored successfully to test instance
- [ ] Log retention ≥ 30 days in log aggregation system

---

## 10. Go / No-Go Sign-Off

| Area | Owner | Status | Date |
|------|-------|--------|------|
| Schema migrations | DBA / Platform | | |
| Security review | Security | | |
| Load test results | Platform | | |
| Observability setup | SRE | | |
| On-call briefing | EM | | |

**Deployment is blocked until all `[BLOCKING]` sections are PASS and all sign-off rows have a date.**
