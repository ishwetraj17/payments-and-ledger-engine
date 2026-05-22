package com.firstclub.payments.dlq;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;
import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry.WebhookDlqStatus;
import com.firstclub.notifications.webhooks.dlq.repository.WebhookDlqRepository;
import com.firstclub.payments.repository.DeadLetterMessageRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Exports Micrometer gauges tracking the age of the oldest unresolved DLQ entry
 * in both the outbox and webhook dead-letter tables.
 *
 * <p>Metrics:
 * <ul>
 *   <li>{@code dlq.outbox.oldest.age.seconds} — age of the oldest unresolved
 *       {@code dead_letter_messages} row.</li>
 *   <li>{@code dlq.webhook.oldest.age.seconds} — age of the oldest non-RESOLVED,
 *       non-POISONED {@code webhook_dlq_entries} row in QUEUED state.</li>
 * </ul>
 *
 * <p>Gauges are refreshed every 60 seconds (initial delay 30 s) to avoid DB
 * contention at startup.  Both gauges report 0 when the DLQ is empty.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DlqAgeMetrics {

    private final DeadLetterMessageRepository dlmRepo;
    private final WebhookDlqRepository        webhookDlqRepo;
    private final MeterRegistry               meterRegistry;

    public final AtomicLong oldestOutboxDlqAgeSeconds  = new AtomicLong(0);
    public final AtomicLong oldestWebhookDlqAgeSeconds = new AtomicLong(0);

    @PostConstruct
    public void registerMetrics() {
        Gauge.builder("dlq.outbox.oldest.age.seconds", oldestOutboxDlqAgeSeconds, AtomicLong::get)
                .description("Age in seconds of the oldest unresolved outbox DLQ message")
                .register(meterRegistry);

        Gauge.builder("dlq.webhook.oldest.age.seconds", oldestWebhookDlqAgeSeconds, AtomicLong::get)
                .description("Age in seconds of the oldest unresolved webhook DLQ entry")
                .register(meterRegistry);
    }

    @Scheduled(fixedRate = 60_000, initialDelay = 30_000)
    public void refresh() {
        refreshOutboxDlqAge();
        refreshWebhookDlqAge();
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    public void refreshOutboxDlqAge() {
        try {
            List<LocalDateTime> rows = dlmRepo.findOldestCreatedAt();
            if (rows.isEmpty() || rows.get(0) == null) {
                oldestOutboxDlqAgeSeconds.set(0);
            } else {
                LocalDateTime oldest = rows.get(0);
                long ageSeconds = Duration.between(oldest, LocalDateTime.now()).getSeconds();
                oldestOutboxDlqAgeSeconds.set(Math.max(0, ageSeconds));
            }
        } catch (Exception e) {
            log.warn("DlqAgeMetrics: failed to refresh outbox DLQ age", e);
        }
    }

    public void refreshWebhookDlqAge() {
        try {
            List<WebhookDlqEntry> queued = webhookDlqRepo.findByStatus(WebhookDlqStatus.QUEUED);
            if (queued.isEmpty()) {
                oldestWebhookDlqAgeSeconds.set(0);
            } else {
                LocalDateTime oldest = queued.stream()
                        .map(WebhookDlqEntry::getCreatedAt)
                        .min(LocalDateTime::compareTo)
                        .orElse(LocalDateTime.now());
                long ageSeconds = Duration.between(oldest, LocalDateTime.now()).getSeconds();
                oldestWebhookDlqAgeSeconds.set(Math.max(0, ageSeconds));
            }
        } catch (Exception e) {
            log.warn("DlqAgeMetrics: failed to refresh webhook DLQ age", e);
        }
    }
}
