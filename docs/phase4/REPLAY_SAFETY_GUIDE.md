# Replay Safety Guide — FirstClub Payments & Ledger Engine

## Golden Rule

**Never replay an event range that includes events already successfully applied to the live ledger without first running a dry-run and checking reconciliation.**

Replay is a powerful recovery tool. Used incorrectly, it can produce double-posted ledger entries that require manual reversal.

---

## 1. When Replay is Safe

| Scenario | Safe? | Notes |
|----------|-------|-------|
| Replaying events that were never consumed (consumer was down) | ✅ | Idempotency guard prevents double-apply even if some events were partially processed |
| Replaying into a clean projection (just rebuilt or truncated) | ✅ | No prior state to conflict with |
| Dry-run replay (dryRun=true) | ✅ | Always safe — reads only, no writes |
| Replaying a range already applied live | ⚠️ DANGER | Idempotency guard *must* be working; verify with dry-run first |
| Replaying across a schema migration boundary | ⚠️ CAUTION | Events before and after the migration may have different payload shapes |
| Replaying with `fromEventId=1` on a live system | 🚫 DO NOT | Will replay all historical events into live state |

---

## 2. Pre-Replay Checklist

Before every non-dry-run replay:

- [ ] Confirm the event range (fromEventId, toEventId) does not overlap with already-applied events unless idempotency is verified
- [ ] Run dry-run first: `POST /api/v2/admin/replay {"dryRun": true, "fromEventId": X, "toEventId": Y}`
- [ ] Review dry-run audit log for `BLOCKED` outcomes — each BLOCKED event means the idempotency guard activated
- [ ] Check that `replay_active < 3` (concurrency cap not exhausted)
- [ ] Confirm no stuck RUNNING executions exist:
  ```sql
  SELECT id, started_at FROM replay_executions WHERE status='RUNNING';
  ```
- [ ] If replaying to fix a financial discrepancy: run reconciliation before AND after to measure delta

---

## 3. Replay Execution Lifecycle

```
POST /api/v2/admin/replay
  → creates ReplayExecution (status=RUNNING, last_cursor=fromEventId)
  → acquires DB advisory lock (prevents duplicate execution of same range)
  → pages through events: WHERE id > last_cursor AND id <= toEventId LIMIT page_size
    → per-event: dispatch to handler, write ReplayAuditLogEntry (outcome: REPLAYED/BLOCKED/FAILED/DRY_RUN)
    → per-page: REQUIRES_NEW transaction updates last_cursor in replay_executions
  → on completion: status=DONE
  → on cancellation: status=CANCELLED
  → on exception: status=FAILED, error_message set
  → on JVM crash: status stays RUNNING → StuckReplayRecoveryScheduler force-fails after 4h
```

### Cursor checkpointing
`last_cursor` is updated after each page in a `REQUIRES_NEW` transaction. If the JVM crashes mid-replay, a re-run from `last_cursor` resumes from the last safe position without re-processing already-completed pages.

---

## 4. Reading the Audit Log

After a replay completes, the `replay_audit_log` table contains one row per event processed:
```sql
SELECT outcome, COUNT(*), MIN(created_at), MAX(created_at)
FROM replay_audit_log
WHERE execution_id = <execution_id>
GROUP BY outcome;
```

| Outcome | Meaning | Action |
|---------|---------|--------|
| REPLAYED | Event handler ran and succeeded | Normal |
| BLOCKED | Idempotency guard detected duplicate; event skipped | Expected for already-applied events |
| FAILED | Event handler threw an exception | Investigate; may need targeted fix |
| DRY_RUN | Dry-run mode — no actual write performed | Normal for dry-run executions |

A replay with all BLOCKED outcomes is safe — it means every event was already applied and the idempotency guard worked correctly.

A replay with FAILED outcomes means some events could not be re-applied. Check:
```sql
SELECT original_event_id, event_type, error_message
FROM replay_audit_log
WHERE execution_id = <execution_id> AND outcome = 'FAILED';
```

---

## 5. Cancellation

Cancel a running replay:
```
DELETE /api/v2/admin/replay/{executionRef}
Authorization: Bearer <admin-jwt>
```

Cancellation is cooperative — the replay thread checks the cancellation flag between pages. It may take up to one full page processing cycle (typically < 1 second at page_size=100) to stop.

After cancellation, `last_cursor` reflects the last successfully checkpointed page. To resume:
```
POST /api/v2/admin/replay
{ "fromEventId": <last_cursor>, "toEventId": <original_to> }
```

---

## 6. Schema Migration Boundary Safety

Events before a schema migration may have a different JSON payload shape than events after. Replaying across a migration boundary requires the event handler to support both payload versions.

**Check before replaying across a known migration:**
```sql
SELECT MIN(id), MAX(id), created_at::date
FROM outbox_events
GROUP BY created_at::date
ORDER BY created_at::date;
```

Identify the migration date, then ensure `fromEventId` is either entirely before or entirely after the migration. If the range spans the migration, use `dryRun=true` first and check for `FAILED` outcomes due to deserialization errors.

---

## 7. Concurrency and Ordering Guarantees

### Within a single replay execution
Events are replayed in ascending `event_id` order (cursor-based). The handler sees events in the same order they were originally produced.

### Across concurrent replay executions
Up to 3 replays can run simultaneously. They operate on independent event ranges (enforced by the DB advisory lock check). If ranges overlap, the second will fail to acquire the lock and will be rejected.

### Replay vs. live outbox poller
The outbox poller runs concurrently with replay. If a live event is published during a replay, the replay does not see it (cursor is bounded by `toEventId` set at start time). There is no interference between live event flow and replay.

---

## 8. DRY_RUN Mode

Dry-run mode processes every event through the full dispatch path but:
1. Does NOT apply any writes from event handlers
2. DOES write `ReplayAuditLogEntry` with outcome=DRY_RUN
3. DOES update `last_cursor` (safe to resume from cursor after dry-run)

Use dry-run to:
- Validate that all events in a range are parseable and dispatchable
- Measure expected BLOCKED vs. REPLAYED ratio before a live replay
- Stress-test event handlers without side effects

Dry-run throughput is higher than live replay because handlers skip their DB writes.
