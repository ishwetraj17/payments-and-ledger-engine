# Phase 1 Reconciliation Runbook

Operational procedures for managing reconciliation runs, investigating mismatches, and recovering from failures.

---

## Architecture Overview

```
NightlyReconScheduler
    → ReconciliationService.runForDate(date)
        → SELECT recon_reports WHERE report_date = ? FOR UPDATE
        → If COMPLETED: return cached (unless forceRun=true)
        → If RUNNING: wait for lock (serialized by FOR UPDATE)
        → Set run_state = RUNNING (pessimistic lock held)
        → Execute all mismatch checks (a–f)
        → Persist ReconReport + ReconMismatch rows
        → Set run_state = COMPLETED or FAILED
```

**Isolation:** `SERIALIZABLE` on all reconciliation transactions.  
**State machine:** `RUNNING → COMPLETED | FAILED`  
**Idempotency:** `forceRun=false` returns existing COMPLETED result without re-executing.

---

## Mismatch Types and Severity

| MismatchType | Severity | Description |
|---|---|---|
| `INVOICE_NO_PAYMENT` | HIGH | Invoice exists with no captured payment |
| `PAYMENT_NO_INVOICE` | HIGH | Captured payment with no matching invoice |
| `AMOUNT_MISMATCH` | HIGH | Invoice amount ≠ payment amount |
| `DUPLICATE_GATEWAY_TXN` | CRITICAL | Same gateway transaction ID appears twice |
| `PAYMENT_LEDGER_VARIANCE` | CRITICAL | Payment amount ≠ sum of ledger lines for that payment |
| `LEDGER_BATCH_VARIANCE` | HIGH | Ledger total ≠ settlement batch total |
| `BATCH_STATEMENT_VARIANCE` | HIGH | Settlement batch ≠ external statement |
| `ORPHAN_GATEWAY_PAYMENT` | CRITICAL | Gateway confirmed payment, no local record |
| `DUPLICATE_SETTLEMENT` | CRITICAL | Multiple settlement batches for same merchant+date |
| `MISSING_LEDGER_ENTRY` | CRITICAL | Captured payment missing PAYMENT_CAPTURED ledger entry |
| `STALE_INITIATED_DUNNING` | MEDIUM | DunningExecutionLog stuck in INITIATED > stale threshold |

---

## Daily Recon Checklist

1. **Verify run completed**
   ```sql
   SELECT report_date, run_state, mismatch_count, completed_at
   FROM recon_reports
   WHERE report_date = CURRENT_DATE - 1
   ORDER BY completed_at DESC LIMIT 1;
   ```
   Expected: `run_state = COMPLETED`.

2. **Check for CRITICAL mismatches**
   ```sql
   SELECT m.type, m.status, m.amount_expected, m.amount_actual, m.reference_id
   FROM recon_mismatches m
   JOIN recon_reports r ON m.report_id = r.id
   WHERE r.report_date = CURRENT_DATE - 1
     AND m.type IN ('ORPHAN_GATEWAY_PAYMENT', 'DUPLICATE_GATEWAY_TXN',
                    'PAYMENT_LEDGER_VARIANCE', 'DUPLICATE_SETTLEMENT',
                    'MISSING_LEDGER_ENTRY')
     AND m.status = 'OPEN'
   ORDER BY m.type;
   ```
   If any rows returned: **page on-call**.

3. **Review non-critical mismatches**
   ```sql
   SELECT type, COUNT(*), SUM(ABS(amount_expected - amount_actual)) as total_variance
   FROM recon_mismatches m
   JOIN recon_reports r ON m.report_id = r.id
   WHERE r.report_date = CURRENT_DATE - 1
     AND m.status = 'OPEN'
   GROUP BY type
   ORDER BY COUNT(*) DESC;
   ```

---

## Forcing a Re-run

Use `forceRun=true` to re-execute a completed or failed run:

```bash
# Via admin API
curl -X POST "https://api.internal/api/v2/admin/recon/run?date=2026-05-20&forceRun=true" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

Or via repair action:
```bash
curl -X POST "https://api.internal/api/v2/admin/repair/execute" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"actionId": "recon-run", "parameters": {"date": "2026-05-20", "forceRun": true}}'
```

---

## Resolving Mismatches

### Mark as AUTO_RESOLVED (system resolved)
```bash
curl -X PATCH "https://api.internal/api/v2/admin/recon/mismatches/{id}/resolve" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"status": "AUTO_RESOLVED", "note": "Delayed ledger post now present - verified"}'
```

### Mark as FALSE_POSITIVE (timing artefact)
```bash
curl -X PATCH "https://api.internal/api/v2/admin/recon/mismatches/{id}/resolve" \
  -d '{"status": "FALSE_POSITIVE", "note": "Cross-midnight payment, ledger posted on next day"}'
```

### Mark as REQUIRES_MANUAL_REVIEW
```bash
curl -X PATCH "https://api.internal/api/v2/admin/recon/mismatches/{id}/resolve" \
  -d '{"status": "REQUIRES_MANUAL_REVIEW", "note": "Escalating to finance team"}'
```

---

## Investigating MISSING_LEDGER_ENTRY

1. **Identify the payment:**
   ```sql
   SELECT * FROM payments WHERE id = :referenceId;
   ```

2. **Verify payment is CAPTURED:**
   ```sql
   SELECT p.id, p.status, pi.status as intent_status
   FROM payments p JOIN payment_intents_v2 pi ON p.payment_intent_id = pi.id
   WHERE p.id = :referenceId;
   ```

3. **Confirm no ledger entry:**
   ```sql
   SELECT * FROM ledger_entries
   WHERE reference_type = 'PAYMENT' AND reference_id = :referenceId;
   ```

4. **Check for posting failure in logs:**
   Search structured logs for `ledgerEntryId` correlated with `paymentIntentId = :intentId`. Look for `PAYMENT_CAPTURED_LEDGER_FAILED` events.

5. **Re-post the ledger entry (if payment is confirmed valid):**
   ```bash
   curl -X POST "https://api.internal/api/v2/admin/repair/execute" \
     -d '{"actionId": "ledger-snapshot-rebuild", "parameters": {"paymentId": :referenceId}}'
   ```

6. **Verify after repair:**
   ```sql
   SELECT * FROM ledger_entries
   WHERE reference_type = 'PAYMENT' AND reference_id = :referenceId;
   ```

7. **Mark mismatch resolved:**
   Update status to `AUTO_RESOLVED` with a note.

---

## Investigating STALE_INITIATED_DUNNING

1. **Find the stale execution log:**
   ```sql
   SELECT * FROM dunning_execution_logs
   WHERE state = 'INITIATED'
     AND updated_at < NOW() - INTERVAL '2 hours'
   ORDER BY updated_at ASC;
   ```

2. **Check if the dunning action actually executed:**
   - Check payment gateway logs for the charge
   - Check external dunning system for delivery record

3. **If action executed but log is stale:** Mark execution log as `COMPLETED` manually, then resolve mismatch as `AUTO_RESOLVED`.

4. **If action did NOT execute:** Re-trigger the dunning for that subscription/invoice. Check for upstream system outages.

---

## Recon Report FAILED State

A report in FAILED state means an exception occurred during `executeRecon`. The error is stored in `recon_reports.error_message`.

```sql
SELECT error_message FROM recon_reports WHERE report_date = :date;
```

**Common causes:**
- Database connection timeout during SERIALIZABLE transaction — re-run.
- `MISSING_LEDGER_ENTRY` or `STALE_INITIATED_DUNNING` found — these are not exceptions; FAILED state with mismatch rows means the run completed but found issues.
- Infrastructure failure — check application logs.

Re-run after investigating:
```bash
# Force a fresh run even though state is FAILED
POST /api/v2/admin/recon/run?date=:date&forceRun=true
```

---

## Alerting Configuration

Configure these alerts in your observability platform:

| Alert | Condition | Severity |
|---|---|---|
| Recon run not completed | No COMPLETED report for CURRENT_DATE - 1 by 08:00 local | HIGH |
| CRITICAL mismatch open | Any OPEN mismatch of critical types | CRITICAL |
| Recon stale dunning | `integrity.recon.stale.dunning.total` > 0 | MEDIUM |
| Recon missing ledger | `integrity.recon.missing.ledger.entry.total` > 0 | HIGH |
| Recon run in RUNNING state > 60 min | SELECT ... WHERE run_state = 'RUNNING' AND created_at < NOW() - 60 min | HIGH |
