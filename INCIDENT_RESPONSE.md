# FirstClub Payment Platform — Incident Response Playbook

> **Last updated:** 2026-05-22  
> **Severity definitions:** P0 = customer-impacting / financial risk; P1 = degraded experience; P2 = non-critical anomaly

---

## Severity Matrix

| Severity | Condition | Response SLA | Examples |
|----------|-----------|-------------|---------|
| **P0** | Payment processing down, duplicate charges, ledger corruption | Page immediately | Error rate >5%, circuit breaker open, duplicate SUCCEEDED attempts |
| **P1** | Degraded but functional, elevated latency, CB HALF_OPEN | Respond within 1 hour | P99 >3s, outbox backlog >5 min, webhook failures >10% |
| **P2** | Non-critical anomaly, metrics spike, recovery in progress | Respond within 4 hours | UNKNOWN payments accumulating, risk block rate spike |

---

## Incident Severity Decision Tree

```
Is money moving incorrectly? (duplicate charges, wrong amounts)
  YES → P0 — Emergency stop, immediately escalate to payments team
  NO  ↓

Are payments being accepted at all?
  NO (error rate >5%)  → P0 — Check gateway, DB, app health
  YES ↓

Is latency SLO breached? (P99 > 3s for 5+ minutes)
  YES → P1 — Check DB pool, gateway latency, GC pressure
  NO  ↓

Is the outbox backing up? (backlog >5 min old)
  YES → P1 — Check outbox poller, DB connections
  NO  ↓

Other anomaly → P2
```

---

## P0: Duplicate Charge Response

**Signal:** `payment_attempts` table has >1 SUCCEEDED attempt for the same `payment_intent_id`.

### Immediate actions

```bash
# 1. Stop the dunning scheduler to prevent further charges
psql -c "UPDATE feature_flags SET enabled=false WHERE flag_name='dunning.scheduler.enabled';"

# 2. Identify affected payment intents
psql -c "
SELECT payment_intent_id, COUNT(*) as charge_count, SUM(amount) as total_charged
FROM payment_attempts pa
JOIN payment_intents_v2 pi ON pa.payment_intent_id = pi.id
WHERE pa.status = 'SUCCEEDED'
GROUP BY payment_intent_id
HAVING COUNT(*) > 1
ORDER BY total_charged DESC;
"

# 3. For each affected intent, identify which charge is the duplicate
# (The earlier SUCCEEDED attempt is the legitimate one)

# 4. Initiate refund for duplicate charge (manual, via gateway dashboard)

# 5. Fix ledger entries to remove duplicate credits
psql -c "
-- ONLY after confirmed with payments lead
DELETE FROM ledger_entries WHERE id = <DUPLICATE_ENTRY_ID>;
"
```

### Root cause analysis

Common causes:
- **Idempotency key collision** — two different `(intentId, attemptNumber)` combinations mapping to the same gateway idempotency key
- **Race condition in concurrent dunning** — advisory lock failure (check `pg_try_advisory_xact_lock` usage in `DunningServiceV2`)
- **Outbox reprocessing** — outbox event processed twice (check aggregate_sequence uniqueness constraint)
- **Application restart during charge** — attempt marked UNKNOWN, reconciliation marked SUCCEEDED, then original thread also marked SUCCEEDED

---

## P0: Ledger Corruption Response

**Signal:** Ledger balance check fails — total debits ≠ total credits for an account.

```bash
# Identify corrupted accounts
psql -c "
SELECT account_id,
  SUM(CASE WHEN entry_type='DEBIT'  THEN amount ELSE 0 END) as total_debits,
  SUM(CASE WHEN entry_type='CREDIT' THEN amount ELSE 0 END) as total_credits,
  ABS(SUM(CASE WHEN entry_type='DEBIT' THEN amount ELSE -amount END)) as imbalance
FROM ledger_entries
GROUP BY account_id
HAVING ABS(SUM(CASE WHEN entry_type='DEBIT' THEN amount ELSE -amount END)) > 0.01
ORDER BY imbalance DESC;
"
```

### Do NOT

- Do NOT delete ledger entries
- Do NOT update amounts in existing entries
- Ledger entries are append-only (enforced by DB trigger in V81 migration)

### Do

- Create correction entries (DEBIT or CREDIT) to rebalance, with `correction_ref` pointing to the original problematic entry
- Document the correction in the audit log
- Escalate to the finance team for any entry >₹1000

---

## P1: Gateway Timeout Spike

See [RUNBOOKS.md — GatewayCircuitBreakerOpen](./RUNBOOKS.md#2-gatewaycircuitbreakeropen).

---

## P1: Outbox Backlog Growing

See [RUNBOOKS.md — OutboxBacklogCriticallyOld](./RUNBOOKS.md#3-outboxbacklogcriticallyold).

---

## Post-Incident Checklist

After every P0 and P1 incident:

- [ ] Immediate mitigation documented
- [ ] Root cause identified
- [ ] Timeline reconstructed from logs + traces
- [ ] Financial impact assessed (count of affected transactions, amounts)
- [ ] Customer notification drafted (if applicable)
- [ ] Corrective action items filed (code fix, config change, monitoring improvement)
- [ ] Blameless post-mortem scheduled within 48 hours
- [ ] Alert thresholds reviewed — were they too sensitive / not sensitive enough?

---

## Communication Templates

### P0 Internal Escalation

```
[INCIDENT P0] Payment platform — <brief description>
Time: <HH:MM UTC>
Impact: <N> payment intents affected, <₹amount> at risk
Status: Investigating / Mitigating / Resolved
Owner: <name>
Bridge: <link>
Next update: +15 min
```

### P0 Customer-Facing (if applicable)

```
We are aware of an issue affecting payment processing.
Our engineering team is actively investigating.
No data has been lost. We will provide an update within 30 minutes.
```

---

## Contact Matrix

| Role | Escalation Path |
|------|----------------|
| On-call engineer | PagerDuty rotation |
| Payments lead | Direct Slack + phone |
| Finance team | Required for any duplicate charge confirmation |
| Gateway support (prod) | Via gateway's merchant support portal |
