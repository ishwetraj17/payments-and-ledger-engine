package com.firstclub.payments.service;

import com.firstclub.platform.time.ClockService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Validates inbound webhook signatures using a Stripe-style timestamped format.
 *
 * <h3>Header format</h3>
 * <pre>
 *   X-Signature: t=1698765432,v1=hex(hmac-sha256(t + "." + payload, secret))
 * </pre>
 *
 * <h3>Verification steps</h3>
 * <ol>
 *   <li>Parse {@code t} (epoch seconds) and {@code v1} (HMAC hex) from the header.</li>
 *   <li>Reject if {@code |now - t| > toleranceSeconds} — prevents replay attacks.</li>
 *   <li>Compute {@code hmac(t + "." + payload)} and compare with {@code v1}
 *       using constant-time comparison.</li>
 * </ol>
 *
 * <h3>Replay-attack window</h3>
 * Default tolerance is 300 seconds (configurable via
 * {@code payments.webhook.freshness.tolerance-seconds}).
 *
 * <h3>Observability</h3>
 * Emits {@code webhook.validation.total{result=ok|stale|invalid_sig|malformed}} counters.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WebhookFreshnessValidator {

    static final String METRIC_VALIDATION  = "webhook.validation.total";
    static final String TAG_RESULT         = "result";
    static final String RESULT_OK          = "ok";
    static final String RESULT_STALE       = "stale";
    static final String RESULT_INVALID_SIG = "invalid_sig";
    static final String RESULT_MALFORMED   = "malformed";

    private final WebhookSignatureService signatureService;
    private final MeterRegistry           meterRegistry;
    private final ClockService            clockService;

    @Value("${payments.webhook.freshness.tolerance-seconds:300}")
    private long toleranceSeconds;

    private Counter okCounter;
    private Counter staleCounter;
    private Counter invalidSigCounter;
    private Counter malformedCounter;

    @PostConstruct
    void init() {
        okCounter         = counter(RESULT_OK);
        staleCounter      = counter(RESULT_STALE);
        invalidSigCounter = counter(RESULT_INVALID_SIG);
        malformedCounter  = counter(RESULT_MALFORMED);
    }

    /**
     * Validates the timestamped webhook signature header against the payload.
     *
     * @param payload         raw request body
     * @param signatureHeader value of the {@code X-Signature} header
     * @return {@link ValidationResult} describing the outcome
     */
    public ValidationResult validate(String payload, String signatureHeader) {
        if (payload == null || signatureHeader == null || signatureHeader.isBlank()) {
            malformedCounter.increment();
            log.debug("[webhook-freshness] Malformed header — null or blank");
            return ValidationResult.MALFORMED;
        }

        TimestampedHeader parsed = parseHeader(signatureHeader);
        if (parsed == null) {
            malformedCounter.increment();
            log.debug("[webhook-freshness] Malformed header — cannot parse t= or v1=");
            return ValidationResult.MALFORMED;
        }

        Instant now = clockService.now();
        Instant eventTime = Instant.ofEpochSecond(parsed.timestamp());
        long ageSeconds = Math.abs(Duration.between(eventTime, now).getSeconds());

        if (ageSeconds > toleranceSeconds) {
            staleCounter.increment();
            log.warn("[webhook-freshness] Stale webhook rejected: age={}s tolerance={}s",
                    ageSeconds, toleranceSeconds);
            return ValidationResult.STALE;
        }

        String signed = parsed.timestamp() + "." + payload;
        boolean valid = signatureService.verify(signed, parsed.hmacHex());

        if (!valid) {
            invalidSigCounter.increment();
            log.warn("[webhook-freshness] Invalid signature");
            return ValidationResult.INVALID_SIGNATURE;
        }

        okCounter.increment();
        return ValidationResult.OK;
    }

    /**
     * Builds a valid {@code X-Signature} header value for the given payload and timestamp.
     * Use this in test helpers or gateway simulation to generate correctly signed events.
     *
     * @param payload      raw event body
     * @param epochSeconds timestamp to embed in the header
     * @return header string in format {@code t={ts},v1={hex}}
     */
    public String sign(String payload, long epochSeconds) {
        String signed = epochSeconds + "." + payload;
        String hex = signatureService.sign(signed);
        return "t=" + epochSeconds + ",v1=" + hex;
    }

    // ── Enums ─────────────────────────────────────────────────────────────────

    public enum ValidationResult {
        /** Timestamp within tolerance and HMAC matches. */
        OK,
        /** Timestamp is older than the tolerance window — potential replay. */
        STALE,
        /** HMAC does not match. */
        INVALID_SIGNATURE,
        /** Header is missing, blank, or cannot be parsed. */
        MALFORMED;

        public boolean isValid() { return this == OK; }
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    private TimestampedHeader parseHeader(String header) {
        long timestamp = -1;
        String hmacHex = null;

        for (String part : header.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                try {
                    timestamp = Long.parseLong(trimmed.substring(2));
                } catch (NumberFormatException e) {
                    return null;
                }
            } else if (trimmed.startsWith("v1=")) {
                hmacHex = trimmed.substring(3);
            }
        }

        if (timestamp < 0 || hmacHex == null || hmacHex.isBlank()) {
            return null;
        }
        return new TimestampedHeader(timestamp, hmacHex);
    }

    private Counter counter(String result) {
        return Counter.builder(METRIC_VALIDATION)
                .tag(TAG_RESULT, result)
                .description("Webhook signature validation outcomes")
                .register(meterRegistry);
    }

    private record TimestampedHeader(long timestamp, String hmacHex) {}
}
