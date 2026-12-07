# Security Model — Payments and Ledger Engine

## Threat Model Summary

The platform processes financial transactions and ledger mutations for multiple merchants (tenants). The primary security concerns are:
1. **Cross-tenant data access** — merchant A reads merchant B's ledger
2. **Unauthorized admin operations** — unauthenticated replay, DLQ manipulation, feature flag changes
3. **Replay abuse** — replaying events to artificially inflate ledger balances
4. **Audit trail tampering** — modifying replay_audit_log to hide fraudulent replay

Full threat model: `docs/threat-model.md`.

---

## 1. Authentication

### JWT-based authentication
All API requests require a Bearer JWT in the `Authorization` header. The application validates:
- **Signature**: verified against configured JWKS URI or symmetric key
- **Expiry** (`exp` claim): rejected if expired
- **Issuer** (`iss` claim): must match `app.security.jwt.issuer`
- **Audience** (`aud` claim): must match `app.security.jwt.audience`

Configuration:
```yaml
app.security.jwt:
  issuer: "https://auth.payments-ledger.io"
  audience: "payments-ledger-payments-api"
  jwks-uri: "https://auth.payments-ledger.io/.well-known/jwks.json"
  # OR for symmetric (development only):
  # secret: "${JWT_SECRET}"
```

**Do not use symmetric secrets in production** — rotate to asymmetric RS256/ES256.

---

## 2. Authorization

### Role model
| Role | Granted To | Capabilities |
|------|-----------|-------------|
| `ROLE_MERCHANT` | Merchant API keys | Read own data, create payments, view own ledger |
| `ROLE_ADMIN` | Internal operators | All admin endpoints, replay, DLQ, feature flags |
| `ROLE_READ_ONLY` | Monitoring / audit | GET endpoints only, no mutations |

### Admin endpoint protection
All admin endpoints are annotated with `@PreAuthorize("hasRole('ADMIN')")`:
```
POST   /api/v2/admin/replay
DELETE /api/v2/admin/replay/{ref}
POST   /api/v2/admin/dlq/bulk-replay
POST   /api/v2/admin/dlq/{id}/quarantine
PUT    /api/v2/admin/feature-flags/{name}
POST   /api/v2/admin/reconciliation/run
POST   /api/v2/admin/projections/{name}/rebuild
```

Unauthenticated or non-admin requests receive HTTP 403 (not 401) to prevent user enumeration.

### Merchant data scoping
Merchant-scoped endpoints extract `merchantId` from the JWT `sub` claim and scope all queries to that tenant:
```java
String merchantId = SecurityContextHolder.getContext()
    .getAuthentication().getName();
// All repository queries include WHERE merchant_id = :merchantId
```

---

## 3. Tenant Isolation (Row-Level Security)

PostgreSQL RLS is enforced on all tenant-scoped tables. The application sets the session variable before executing queries:
```sql
SET LOCAL app.current_merchant_id = '<merchant_id>';
```

RLS policy example:
```sql
CREATE POLICY tenant_isolation ON ledger_entries
  USING (merchant_id = current_setting('app.current_merchant_id'));
```

**Verification test:**
```sql
SET app.current_merchant_id = 'merchant_A';
SELECT COUNT(*) FROM ledger_entries WHERE merchant_id = 'merchant_B';
-- Must return 0
```

Admin operations use a superuser connection that bypasses RLS — ensure admin connection credentials are not exposed in merchant-facing code paths.

---

## 4. Rate Limiting

### Replay rate limiting
Replay endpoints are rate-limited to prevent abuse:
- `POST /api/v2/admin/replay`: max 10 requests/minute per IP
- `POST /api/v2/admin/dlq/bulk-replay`: max 5 requests/minute per IP

Rate limiter is enforced in the gateway layer (nginx / Spring Gateway) and also at the service level via `RateLimitInterceptor`.

### API-level rate limiting
General API rate limits (enforced per merchant_id from JWT):
- Default: 1000 req/min per merchant
- Burst: 100 req/10s

---

## 5. Audit Trail Integrity

### replay_audit_log
Every event processed during a replay is recorded in `replay_audit_log`:
- `execution_id` links to the replay execution
- `original_event_id` links to the source outbox event
- `outcome` (REPLAYED/BLOCKED/FAILED/DRY_RUN) is immutable after write
- `created_at` is set by the DB server (`DEFAULT NOW()`)

The audit log is append-only. There is no DELETE or UPDATE endpoint for audit entries. Operators with DB access should not modify this table outside of a formal incident review.

### Idempotency guard
Replaying the same event range twice does not produce double ledger entries. The idempotency key is the `event_id` + `aggregate_id` pair. Downstream consumers check this before applying mutations.

---

## 6. Secrets Management

| Secret | Storage | Rotation |
|--------|---------|---------|
| DB password | Environment variable / secrets manager | 90 days |
| JWT signing key (if symmetric) | Environment variable / secrets manager | 30 days |
| JWKS endpoint cert | Auto-rotated by auth provider | Per auth provider policy |
| API keys (merchant) | DB (hashed with bcrypt) | On merchant request |

**Never commit secrets to source control.** The `application.yml` must not contain production credentials. Use `${ENV_VAR}` placeholders.

---

## 7. Network Security

- All external API traffic: HTTPS (TLS 1.2+) terminated at load balancer
- Internal service-to-service: mTLS or VPC private network (no public exposure of actuator endpoints)
- PostgreSQL: VPC-only access; no public IP
- Prometheus scrape endpoint (`/actuator/prometheus`): accessible from monitoring VPC only; not exposed publicly

---

## 8. Dependency Security

- Run `mvn dependency:check` (OWASP plugin) in CI to catch CVEs in transitive dependencies
- Spring Boot version: pin to latest patch release; review Security Advisories monthly
- PostgreSQL JDBC driver: pin to latest patch; audit for connection-string injection vulnerabilities

---

## 9. Security Testing Coverage

Tests verifying the security model:
- `AdminSecurityIntegrationTest`: asserts 403 on all admin endpoints without ADMIN role
- `TenantIsolationTest`: cross-tenant SQL injection and direct ID manipulation return 0 rows
- `JwtValidationTest`: expired, tampered, wrong-issuer tokens rejected with 401
- `ReplayAuthorizationTest`: replay endpoints require ADMIN role

Run security tests in CI: `mvn test -Dtest="*SecurityTest,*IsolationTest,*AuthorizationTest"`
