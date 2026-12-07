# Local Setup

Payments and Ledger Engine is a Java 17 / Spring Boot modular monolith for
merchant-scoped payment orchestration, simulated gateway processing, ledger
accounting, and reconciliation. The gateway is simulated: this project does
not move real money and is not production-ready.

## Prerequisites

- Java 17
- Maven 3.9+
- Docker Compose (for PostgreSQL)
- `openssl` (to generate the local PII encryption key)

## Quick smoke test (in-memory H2)

```bash
export PII_ENC_KEY="$(openssl rand -base64 32)"
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

Check health at <http://localhost:8080/actuator/health> and browse the API at
<http://localhost:8080/swagger-ui.html>. The dev profile uses an ephemeral H2
database and seeds sample users retained for the legacy membership workload.

The H2 console is available at <http://localhost:8080/h2-console>:

| Setting | Value |
|---|---|
| JDBC URL | `jdbc:h2:mem:payments_ledger` |
| Username | `sa` |
| Password | *(empty)* |

## Run with PostgreSQL

```bash
scripts/dev-up.sh
export PII_ENC_KEY="$(openssl rand -base64 32)"
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

The local Compose database uses `payments_ledger` / `payments_ledger_app` and
a development-only password. Do not reuse these credentials outside local
development. Compose uses a new named volume for this database; any existing
local volume is left untouched. Export and migrate old local data deliberately
if you need it—do not delete volumes as a rebrand step.

For persistent PostgreSQL data, keep the same `PII_ENC_KEY` between runs. See
`.env.example` for environment variables required outside local development.

## Payment-intent walkthrough

Provision an active merchant, customer, payment method, and merchant API key
with both `payments:write` and `payments:read` scopes. Export the IDs and raw
API key (shown only once when created):

```bash
export MERCHANT_ID=1
export CUSTOMER_ID=1
export PAYMENT_METHOD_ID=1
export MERCHANT_API_KEY='<raw-key>'
scripts/demo.sh
```

The walkthrough creates and confirms a V2 payment intent and lists its
simulated gateway attempts.

## Tests

```bash
mvn test
```

The project targets Java 17. Docker-dependent integration tests run when Docker
is available; otherwise Testcontainers-backed tests may be skipped.
