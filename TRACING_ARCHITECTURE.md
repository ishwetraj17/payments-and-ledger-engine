# Distributed Tracing Architecture

## Overview

The platform uses **Micrometer Tracing** with the **OpenTelemetry bridge** (`micrometer-tracing-bridge-otel`) to emit W3C-compatible traces. Traces are collected by **Tempo** (running in Docker Compose) and visualized in **Grafana → Explore → Tempo**.

---

## Trace Propagation Flow

```
HTTP Client
    │  traceparent: 00-{traceId}-{parentSpanId}-01
    ▼
Spring MVC / @RestController
    │  Micrometer auto-instruments incoming requests
    │  Injects traceId + spanId into SLF4J MDC
    ▼
PaymentIntentV2ServiceImpl.confirmPaymentIntent()
    │  Observation: payment.confirm{intentId, merchantId}
    ▼
PaymentGatewayCallService.submitPayment()
    │  Observation: gateway.call{gateway, intentId}
    │  Chaos injection check (OUTBOX_HANDLER_FAILURE)
    ▼
RealisticGatewaySimulator.simulate()
    │  (simulated I/O — no real HTTP)
    ▼
OutboxService.publish()  ← same transaction as confirm
    │
    ├── OutboxPoller  (scheduled)
    │       │  processSingleEvent() → REQUIRES_NEW transaction
    │       ▼
    │   OutboxEventHandler.handle()
    │       │
    │       └── HttpWebhookDispatcher.dispatch()
    │               Outbound HTTP: injects traceparent header from MDC
    ▼
PaymentOutcomeReconciler.reconcile()
    Observation: recon.resolve{intentId, outcome}

DunningServiceV2Impl.runSingleAttemptPhases()
    Phase A: Observation  dunning.phase_a{attemptId}
    Phase B: Observation  dunning.phase_b{attemptId}  ← gateway call
    Phase C: Observation  dunning.phase_c{attemptId}
```

---

## Span Catalogue

| Span Name          | Attributes                          | Emitted By                        |
|--------------------|-------------------------------------|-----------------------------------|
| `payment.confirm`  | `intent.id`, `merchant.id`          | `PaymentIntentV2ServiceImpl`      |
| `gateway.call`     | `gateway.name`, `intent.id`         | `PaymentGatewayCallService`       |
| `recon.resolve`    | `intent.id`, `outcome`              | `PaymentOutcomeReconciler`        |
| `dunning.phase_a`  | `attempt.id`                        | `DunningServiceV2Impl`            |
| `dunning.phase_b`  | `attempt.id`                        | `DunningServiceV2Impl`            |
| `dunning.phase_c`  | `attempt.id`                        | `DunningServiceV2Impl`            |

All span names and attribute key constants are defined in `PaymentObservations.java`.

---

## MDC Fields

| Key       | Source                              | Usage                                         |
|-----------|-------------------------------------|-----------------------------------------------|
| `traceId` | Micrometer / OTel bridge (auto)     | Log correlation, outbound `traceparent` header |
| `spanId`  | Micrometer / OTel bridge (auto)     | Log correlation, outbound `traceparent` header |

MDC is populated automatically when Micrometer Tracing is on the classpath and an active observation exists.

---

## Outbound Trace Propagation

`HttpWebhookDispatcher` reads `traceId` and `spanId` from MDC and constructs a W3C `traceparent` header on every outbound webhook POST:

```
traceparent: 00-{32-hex-traceId}-{16-hex-spanId}-01
```

This allows the webhook recipient to continue the same distributed trace, enabling end-to-end trace correlation from payment confirm through to webhook delivery.

---

## Local Observability Stack (Docker Compose)

| Component  | URL                                    | Credentials   |
|------------|----------------------------------------|---------------|
| Prometheus | http://localhost:9090                  | —             |
| Grafana    | http://localhost:3000                  | admin / admin |
| Tempo      | Grafana → Explore → Tempo data source  | —             |
| App metrics| http://localhost:8080/actuator/prometheus | —          |

### Viewing Traces in Tempo

1. Open Grafana at http://localhost:3000
2. Navigate to **Explore** → select the **Tempo** data source
3. Search by `TraceID` (copied from application logs) or by service name `payments-ledger-payments`
4. Click any span to see attributes (`intent.id`, `merchant.id`, `gateway.name`, etc.)

### Finding Trace IDs in Logs

Every log line emitted inside an active observation includes `traceId` and `spanId` in the structured MDC context:

```
2026-05-22 14:30:00 [http-nio-8080-exec-1] INFO  PaymentIntentV2ServiceImpl
  traceId=4bf92f3577b34da6a3ce929d0e0e4736 spanId=00f067aa0ba902b7
  [payment.confirm] Confirmed payment intent 42 → SUCCEEDED
```

---

## Observation Implementation Pattern

All spans follow the same null-safe pattern to avoid breaking unit tests:

```java
@Nullable
@Autowired(required = false)
private PaymentObservations paymentObservations;

// In the method:
Observation obs = paymentObservations != null
    ? paymentObservations.paymentConfirm(intentId, merchantId).start()
    : Observation.NOOP.start();
try {
    // ... business logic ...
} catch (Exception e) {
    obs.error(e);
    throw e;
} finally {
    obs.stop();
}
```

`Observation.NOOP` is a no-op implementation that allows services to be unit-tested without a Spring context or `ObservationRegistry` mock.

---

## Error Capture

Exceptions thrown inside an observation are captured via `obs.error(e)` before re-throwing. This stamps the span with an error status and the exception class name, visible in Tempo as a red span with an error event.

---

## Adding a New Span

1. Add a factory method to `PaymentObservations.java` returning `Observation`
2. Add the span name constant to `PaymentObservations.SPAN_*`
3. Wrap the business logic using the null-safe pattern above
4. Add a unit test in `PaymentObservationsTest.java` verifying the factory returns non-null
