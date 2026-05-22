package com.firstclub.platform.observability;

import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

import java.util.Map;

/**
 * {@link TaskDecorator} that copies the calling thread's MDC context map into every
 * task submitted to a {@link org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor}.
 *
 * <h3>Why this matters</h3>
 * MDC is backed by {@link ThreadLocal}. When Spring dispatches an {@code @Async} method
 * to a pool thread, the new thread starts with a blank MDC — all structured-log fields
 * (requestId, correlationId, traceId, merchantId, …) silently disappear from async logs.
 *
 * <h3>OTel trace propagation</h3>
 * {@code micrometer-tracing-bridge-otel} injects {@code traceId} and {@code spanId} into
 * MDC via its {@code ObservationHandler}. Capturing the MDC map therefore also captures
 * the current trace context so async logs remain correlated to the originating HTTP span.
 *
 * <h3>Safety</h3>
 * <ul>
 *   <li>Null MDC map (no context set) is handled gracefully.</li>
 *   <li>MDC is cleared in {@code finally} to prevent leaking context between pooled tasks.</li>
 * </ul>
 */
public class MdcContextTaskDecorator implements TaskDecorator {

    @Override
    public Runnable decorate(Runnable runnable) {
        Map<String, String> snapshot = MDC.getCopyOfContextMap();
        return () -> {
            try {
                if (snapshot != null && !snapshot.isEmpty()) {
                    MDC.setContextMap(snapshot);
                }
                runnable.run();
            } finally {
                MDC.clear();
            }
        };
    }
}
