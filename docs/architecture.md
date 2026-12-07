# Payments and Ledger Engine — Architecture

## Product boundary

This repository is a showcase payment orchestration and accounting engine. Its
central path is merchant-scoped payment intents, gateway attempts, ledger
posting, and reconciliation. The gateway is simulated; there is no real payment
provider integration or production deployment claim. Subscription billing and
the older membership flow are supporting workloads, not the product identity.

## Runtime shape

- One Spring Boot application and one Maven module.
- A modular monolith organized into logical Java packages.
- PostgreSQL is the persistent source of truth; H2 is used for a lightweight
  local smoke test.
- Redis is an optional acceleration and coordination layer, not a financial
  source of truth.
- Transactional outbox and domain-event infrastructure support asynchronous
  work without an external broker.

The package boundaries are not independently enforced build modules. Services
are used across many domain interactions, but some code also accesses
repositories across domains.

## Core request path

1. A merchant-scoped API request creates a payment intent.
2. The service validates merchant, customer, amount, and optional payment method.
3. A payment attempt is persisted before calling the simulator.
4. The simulated gateway outcome is persisted separately from the external
   call.
5. Successful outcomes flow into financial posting; ledger entries are
   balanced and corrections use reversals rather than edits.
6. Reconciliation compares expected financial state with gateway-side records
   and exposes mismatches for resolution.

## Main domains

| Domain | Responsibility |
|---|---|
| `merchant` | Tenant ownership, merchant state, and API-key access |
| `customer` | Merchant-scoped customer records and encrypted PII |
| `payments` | Payment intents, attempts, routing, methods, refunds, and disputes |
| `ledger` | Immutable double-entry journal and revenue recognition |
| `recon` | Settlement comparison, mismatch classification, and repair workflow |
| `billing`, `catalog`, `subscription` | Optional billing and recurring-payment workload |
| `outbox`, `events`, `notifications` | Durable event publication, replay, and webhooks |
| `platform`, `integrity`, `risk`, `dunning`, `reporting`, `ops` | Shared controls and supporting capabilities |
| `membership` | Legacy compatibility workload retained from the earlier application |

## Important constraints

- Never edit an applied Flyway migration; add a forward migration instead.
- Keep tenant checks in application queries and PostgreSQL RLS policies where
  enabled.
- Treat gateway timeouts as unknown outcomes requiring reconciliation, not as
  proof that no charge occurred.
- Keep the local simulator, sample credentials, and H2 profile out of
  production use.

For the API lifecycle and local run instructions, see
[`payment-orchestration.md`](payment-orchestration.md) and
[`../SETUP_INSTRUCTIONS.md`](../SETUP_INSTRUCTIONS.md).
