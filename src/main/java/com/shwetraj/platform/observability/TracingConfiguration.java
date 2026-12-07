package com.shwetraj.platform.observability;

import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Distributed tracing configuration for the Payments and Ledger Engine payment platform.
 *
 * <h3>Autoconfiguration baseline</h3>
 * Spring Boot 3 + {@code micrometer-tracing-bridge-otel} auto-configures:
 * <ul>
 *   <li>{@code Tracer} bean backed by the OTel SDK.</li>
 *   <li>MDC injection of {@code traceId} and {@code spanId} on every observation start/stop.</li>
 *   <li>W3C {@code traceparent} / {@code tracestate} header propagation on outbound HTTP.</li>
 *   <li>OTLP gRPC/HTTP export when {@code management.otlp.tracing.endpoint} is set.</li>
 * </ul>
 *
 * <h3>Custom span attributes</h3>
 * Domain services obtain the {@link ObservationRegistry} and use
 * {@link PaymentObservations} to create named observations with typed attributes
 * (merchantId, paymentIntentId, gateway, attemptId). The bridge converts each
 * {@code Observation} into an OTel {@code Span} automatically.
 *
 * <h3>OTLP endpoint</h3>
 * Set {@code management.otlp.tracing.endpoint=http://tempo:4318/v1/traces} in the
 * active profile to ship spans to Grafana Tempo (or any OTLP-compatible backend).
 * Omit the property to keep tracing in-process only (dev default).
 */
@Configuration
@RequiredArgsConstructor
@Slf4j
public class TracingConfiguration {

    /**
     * Convenience factory bean exposing {@link PaymentObservations} so domain services
     * can obtain pre-named observations without boilerplate.
     */
    @Bean
    public PaymentObservations paymentObservations(ObservationRegistry registry) {
        return new PaymentObservations(registry);
    }
}
