package com.firstclub.risk.service;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Optional;

/**
 * Extracts the real client IP address from the current HTTP request.
 *
 * <h3>Proxy handling</h3>
 * Examines headers in order:
 * <ol>
 *   <li>{@code X-Forwarded-For} — first value only (leftmost = client).
 *       Additional values added by intermediaries are ignored to prevent
 *       header-injection spoofing.</li>
 *   <li>{@code X-Real-IP} — set by Nginx as the client IP.</li>
 *   <li>{@code getRemoteAddr()} — direct TCP peer address (reliable only
 *       when there are no reverse proxies).</li>
 * </ol>
 *
 * <h3>Non-request threads</h3>
 * Returns {@link Optional#empty()} when called from async workers, scheduled
 * tasks, or other contexts where no HTTP request is bound to the thread.
 * Callers should treat an absent IP as unknown rather than blocking the request.
 */
@Component
@Slf4j
public class ClientIpExtractor {

    private static final String HDR_XFF      = "X-Forwarded-For";
    private static final String HDR_X_REAL_IP = "X-Real-IP";

    /**
     * Returns the best-effort real client IP, or empty if called off the request thread.
     */
    public Optional<String> extractIp() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            String ip = resolveClientIp(sra.getRequest());
            log.debug("[risk] Resolved client IP: {}", ip);
            return Optional.ofNullable(ip);
        }
        log.debug("[risk] No request context on current thread — clientIp unknown");
        return Optional.empty();
    }

    // ── Extraction logic ──────────────────────────────────────────────────────

    static String resolveClientIp(HttpServletRequest request) {
        String xff = request.getHeader(HDR_XFF);
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].strip();
            if (!first.isEmpty()) {
                return first;
            }
        }
        String xRealIp = request.getHeader(HDR_X_REAL_IP);
        if (xRealIp != null && !xRealIp.isBlank()) {
            return xRealIp.strip();
        }
        return request.getRemoteAddr();
    }
}
