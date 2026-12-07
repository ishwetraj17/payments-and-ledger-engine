# Tenant Isolation Guarantees

## Model

Payments and Ledger Engine is a multi-tenant platform. Each tenant is identified by `merchant_id` (BIGINT).
Tenant isolation is enforced at three layers:
1. **Application layer** — service methods accept `merchantId` and scope queries accordingly
2. **Row-Level Security (RLS)** — PostgreSQL enforces tenant scoping at the DB layer, preventing
   cross-tenant data access even if application code is incorrect
3. **JWT claims** — every authenticated request carries `merchantId` in the JWT; controllers
   bind operations to the JWT claim, not a caller-supplied parameter

## RLS coverage

| Table | Added in | Notes |
|-------|----------|-------|
| `customers` | V67 | Core tenant scope |
| `subscriptions_v2` | V67 | Core tenant scope |
| `invoices` | V67 | Core tenant scope |
| `payment_intents_v2` | V67 | Core tenant scope |
| `outbox_events` | V97 | Event payload scoping |
| `domain_events` | V97 | Event log scoping |
| `audit_entries` | V97 | Compliance audit scoping |

## Tables intentionally without RLS

| Table | Reason |
|-------|--------|
| `idempotency_keys` | merchant_id is VARCHAR (embedded in composite key), not suitable for standard RLS policy |
| `dead_letter_messages` | DLQ ops service needs cross-tenant access for investigation |
| `topology_events` | Infrastructure events, no merchant scope |
| `saga_executions` | Saga log; background monitoring jobs need full visibility |
| `credentials` | Platform-level secret store, no merchant scope |
| `partition_management_log` | Platform metadata |

## RLS policy pattern

All RLS policies use the same pattern (from V67):
```sql
USING (
    merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::BIGINT
)
```

`NULLIF(..., '')` returns `NULL` when the session variable is empty string → the USING clause
evaluates to `FALSE` → 0 rows visible. This is the **safe default for unset context**.

## Setting RLS context

The `RlsTenantContextConfigurer.applyMerchantContext(merchantId)` executes
`SET LOCAL app.current_merchant_id = '<id>'` on the current JDBC connection.

`SET LOCAL` scope is automatically cleared when the transaction commits or rolls back.
Pooled connections never carry stale merchant context to the next request.

## Async jobs and replay paths

**IMPORTANT:** Async jobs (outbox poller, replay service, projection rebuilds, schedulers)
run without a merchant context. They access data via a `BYPASSRLS` database role or by
iterating per-merchant and setting context for each sub-transaction.

**Replay isolation:** The `EventReplayService.replayWithTracking()` method can accept
an optional `merchantId` filter. When set, only events for that merchant are replayed.
When null (admin replay of all merchants), the service must run as `BYPASSRLS` or the
RLS on `domain_events` will block the cross-tenant read.

**Rebuild isolation:** Projection rebuilds access live tables directly. Since `BYPASSRLS`
is required for cross-tenant reads, ensure the application's DB role has this privilege
OR that rebuild queries pass a `SET LOCAL` for each merchant in a loop.

## DLQ cross-tenant boundaries

The `UnifiedDlqController` at `/api/v2/admin/dlq` is restricted to `hasRole('ADMIN')`.
Admin operators can see and replay DLQ entries across all tenants. This is by design —
DLQ investigation requires cross-tenant visibility.

**Risk:** A compromised admin credential can read and replay any tenant's failed events.
Mitigation:
1. Require MFA for admin role
2. Audit all DLQ operations via the audit log
3. Rotate admin credentials regularly

## Verifying isolation

To verify RLS is enforced:
```sql
-- As the application DB user (not BYPASSRLS):
SET app.current_merchant_id = '1001';
SELECT COUNT(*) FROM customers;  -- Should only return merchant 1001's customers

SET app.current_merchant_id = '';
SELECT COUNT(*) FROM customers;  -- Should return 0 (safe default)
```

## Async job propagation

Background jobs that need to scope to a specific merchant must call:
```java
@Transactional
public void processForMerchant(Long merchantId) {
    rlsTenantContextConfigurer.applyMerchantContext(merchantId);
    // ... queries here are scoped to merchantId
}
```

Jobs that need cross-tenant access must use a DB role with `BYPASSRLS` privilege.
