package com.firstclub.platform.lock.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Structured observability for distributed lock operations.
 *
 * <p>All methods emit both an MDC-enriched log line <em>and</em> a
 * Micrometer metric — structured logs for human triage, metrics for alerting.
 *
 * <pre>
 *   lock.acquisition.duration         — Timer, tagged resource_type
 *   lock.acquisition.timeout.total    — Counter, tagged resource_type
 *   lock.acquisition.failure.total    — Counter, tagged resource_type + reason
 *   lock.release.total                — Counter, tagged resource_type + own_lock
 * </pre>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LockMetricsService {

    private final MeterRegistry meterRegistry;

    // MDC key constants — used by log filters / alerting rules
    private static final String MDC_RESOURCE    = "lock.resource";
    private static final String MDC_FENCE_TOKEN = "lock.fenceToken";
    private static final String MDC_ELAPSED_MS  = "lock.elapsedMs";

    private Counter acquisitionTimeouts;
    private Counter releaseOwnLock;
    private Counter releaseStolenLock;

    @PostConstruct
    void init() {
        acquisitionTimeouts = Counter.builder("lock.acquisition.timeout.total")
                .description("Distributed lock acquisition timeouts")
                .register(meterRegistry);
        releaseOwnLock = Counter.builder("lock.release.total")
                .description("Distributed lock releases")
                .tag("own_lock", "true")
                .register(meterRegistry);
        releaseStolenLock = Counter.builder("lock.release.total")
                .description("Distributed lock releases where lock was already expired/stolen")
                .tag("own_lock", "false")
                .register(meterRegistry);
    }

    /**
     * Records a successful lock acquisition.
     *
     * @param resourceType resource type
     * @param resourceId   resource identifier
     * @param fenceToken   the fence token assigned to this lock holder
     * @param elapsed      time taken to acquire (zero for first-attempt successes)
     */
    public void recordAcquisition(String resourceType, String resourceId,
                                   long fenceToken, Duration elapsed) {
        meterRegistry.timer("lock.acquisition.duration", "resource_type", resourceType)
                .record(elapsed);
        try {
            MDC.put(MDC_RESOURCE,    resourceType + "/" + resourceId);
            MDC.put(MDC_FENCE_TOKEN, String.valueOf(fenceToken));
            MDC.put(MDC_ELAPSED_MS,  String.valueOf(elapsed.toMillis()));
            log.info("[LOCK-ACQUIRED] resource={}/{} fenceToken={} elapsedMs={}",
                    resourceType, resourceId, fenceToken, elapsed.toMillis());
        } finally {
            MDC.remove(MDC_RESOURCE);
            MDC.remove(MDC_FENCE_TOKEN);
            MDC.remove(MDC_ELAPSED_MS);
        }
    }

    public void recordRelease(String resourceType, String resourceId, boolean ownLock) {
        if (ownLock) {
            releaseOwnLock.increment();
        } else {
            releaseStolenLock.increment();
        }
        try {
            MDC.put(MDC_RESOURCE, resourceType + "/" + resourceId);
            log.info("[LOCK-RELEASED] resource={}/{} ownLock={}",
                    resourceType, resourceId, ownLock);
        } finally {
            MDC.remove(MDC_RESOURCE);
        }
    }

    public void recordExtension(String resourceType, String resourceId, boolean success) {
        try {
            MDC.put(MDC_RESOURCE, resourceType + "/" + resourceId);
            if (success) {
                log.info("[LOCK-EXTENDED] resource={}/{} success=true", resourceType, resourceId);
            } else {
                log.warn("[LOCK-EXTEND-FAILED] resource={}/{} — lock expired or stolen",
                        resourceType, resourceId);
            }
        } finally {
            MDC.remove(MDC_RESOURCE);
        }
    }

    public void recordAcquisitionTimeout(String resourceType, String resourceId, int attempts) {
        acquisitionTimeouts.increment();
        try {
            MDC.put(MDC_RESOURCE, resourceType + "/" + resourceId);
            log.warn("[LOCK-TIMEOUT] resource={}/{} attempts={}",
                    resourceType, resourceId, attempts);
        } finally {
            MDC.remove(MDC_RESOURCE);
        }
    }

    public void recordAcquisitionFailure(String resourceType, String resourceId, String reason) {
        meterRegistry.counter("lock.acquisition.failure.total",
                "resource_type", resourceType, "reason", reason).increment();
        try {
            MDC.put(MDC_RESOURCE, resourceType + "/" + resourceId);
            log.warn("[LOCK-FAILURE] resource={}/{} reason={}", resourceType, resourceId, reason);
        } finally {
            MDC.remove(MDC_RESOURCE);
        }
    }
}
