package com.firstclub.platform.backpressure;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Configuration properties for the {@link OutboxDepthBackpressureFilter}.
 *
 * <h3>Defaults</h3>
 * <ul>
 *   <li>Shedding is enabled at pressure level 2 (CRITICAL).</li>
 *   <li>Only payment, billing, and subscription mutation paths are subject to shedding.</li>
 * </ul>
 *
 * <p>To disable shedding entirely: {@code app.backpressure.enabled=false}.
 * To shed earlier (at ELEVATED): {@code app.backpressure.shed-at-level=1}.
 */
@ConfigurationProperties(prefix = "app.backpressure")
@Component
@Data
public class BackpressureFilterProperties {

    /**
     * The pressure level at which HTTP request shedding activates.
     * <ul>
     *   <li>0 — never shed (disabled at level gate)</li>
     *   <li>1 — shed at ELEVATED pressure</li>
     *   <li>2 — shed at CRITICAL pressure only (default)</li>
     * </ul>
     */
    private int shedAtLevel = 2;

    /**
     * URL path prefixes subject to request shedding under critical backpressure.
     * Only non-idempotent HTTP methods (POST, PUT, PATCH) on these paths are shed.
     */
    private List<String> shedPaths = List.of(
            "/api/payments",
            "/api/billing",
            "/api/subscriptions"
    );

    /** Master switch — set to {@code false} to bypass all backpressure shedding. */
    private boolean enabled = true;
}
