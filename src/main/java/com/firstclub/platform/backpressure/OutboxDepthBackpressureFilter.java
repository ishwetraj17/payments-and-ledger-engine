package com.firstclub.platform.backpressure;

import com.firstclub.outbox.throttle.OutboxBacklogGuard;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Servlet filter that applies producer-side backpressure by shedding incoming
 * HTTP mutations when the outbox backlog is critically deep.
 *
 * <h3>Mechanism</h3>
 * On every request:
 * <ol>
 *   <li>Reads the current outbox pressure level from {@link OutboxBacklogGuard}.</li>
 *   <li>Adds an {@code X-Backpressure-Level} response header (always).</li>
 *   <li>If pressure is at or above {@code app.backpressure.shed-at-level} (default CRITICAL=2)
 *       AND the incoming request is a non-idempotent mutation (POST/PUT/PATCH) on a
 *       configured shed path, returns HTTP 503 immediately.</li>
 * </ol>
 *
 * <h3>Metrics</h3>
 * <ul>
 *   <li>{@code backpressure.requests.shed.total} — total HTTP requests shed.</li>
 * </ul>
 *
 * <h3>Safety</h3>
 * GET/DELETE and read-only paths are never shed.  Actuator and health-check paths
 * are excluded via {@link #shouldNotFilter(HttpServletRequest)}.
 * The filter is ordered at 3 (after RequestIdFilter and RequestMetricsFilter).
 */
@Component
@Order(3)
@RequiredArgsConstructor
@Slf4j
public class OutboxDepthBackpressureFilter extends OncePerRequestFilter {

    private static final String HEADER_BACKPRESSURE_LEVEL = "X-Backpressure-Level";

    private final OutboxBacklogGuard          backlogGuard;
    private final BackpressureFilterProperties properties;
    private final MeterRegistry               meterRegistry;

    private Counter shedTotal;

    @PostConstruct
    void registerMetrics() {
        shedTotal = Counter.builder("backpressure.requests.shed.total")
                .description("HTTP requests rejected due to outbox backpressure")
                .register(meterRegistry);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws IOException, ServletException {
        if (!properties.isEnabled()) {
            chain.doFilter(request, response);
            return;
        }

        int level = backlogGuard.getCurrentPressureLevel();
        response.setHeader(HEADER_BACKPRESSURE_LEVEL, levelName(level));

        if (level >= properties.getShedAtLevel() && isShedPath(request)) {
            shedTotal.increment();
            log.warn("[BACKPRESSURE] Shedding {} {} — outbox pressure level {}",
                    request.getMethod(), request.getRequestURI(), level);
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"error\":\"service_overloaded\"," +
                    "\"message\":\"High outbox backpressure — retry after 10s\"," +
                    "\"retryAfterSeconds\":10}"
            );
            return;
        }

        chain.doFilter(request, response);
    }

    private boolean isShedPath(HttpServletRequest request) {
        String method = request.getMethod();
        // Only shed non-idempotent mutations under pressure
        if (!method.equals("POST") && !method.equals("PUT") && !method.equals("PATCH")) {
            return false;
        }
        String path = request.getRequestURI();
        return properties.getShedPaths().stream().anyMatch(path::startsWith);
    }

    private String levelName(int level) {
        return switch (level) {
            case 1  -> "ELEVATED";
            case 2  -> "CRITICAL";
            default -> "NORMAL";
        };
    }

    /** Exclude actuator, health, and swagger paths from backpressure shedding. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator")
            || path.startsWith("/swagger-ui")
            || path.startsWith("/v3/api-docs")
            || path.startsWith("/admin");
    }
}
