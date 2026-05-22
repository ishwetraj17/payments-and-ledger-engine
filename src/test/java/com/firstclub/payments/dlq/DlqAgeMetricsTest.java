package com.firstclub.payments.dlq;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;
import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry.WebhookDlqStatus;
import com.firstclub.notifications.webhooks.dlq.repository.WebhookDlqRepository;
import com.firstclub.payments.repository.DeadLetterMessageRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link DlqAgeMetrics}.
 * No Spring context — plain Mockito.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DlqAgeMetrics — Unit Tests")
class DlqAgeMetricsTest {

    @Mock
    private DeadLetterMessageRepository dlmRepo;

    @Mock
    private WebhookDlqRepository webhookDlqRepo;

    private MeterRegistry meterRegistry;
    private DlqAgeMetrics dlqAgeMetrics;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        dlqAgeMetrics = new DlqAgeMetrics(dlmRepo, webhookDlqRepo, meterRegistry);
        dlqAgeMetrics.registerMetrics();
    }

    // ── testRefresh_updatesOldestAge ─────────────────────────────────────────

    @Test
    @DisplayName("refresh — outbox DLQ: sets non-zero age when entries exist")
    void testRefresh_updatesOldestAge() {
        // Simulate a DLQ entry created 1 hour ago
        LocalDateTime oneHourAgo = LocalDateTime.now().minusHours(1);
        when(dlmRepo.findOldestCreatedAt()).thenReturn(List.of(oneHourAgo));
        when(webhookDlqRepo.findByStatus(WebhookDlqStatus.QUEUED)).thenReturn(List.of());

        dlqAgeMetrics.refresh();

        long ageSeconds = dlqAgeMetrics.oldestOutboxDlqAgeSeconds.get();
        assertThat(ageSeconds).isBetween(3500L, 3700L); // ~3600 seconds with tolerance
    }

    @Test
    @DisplayName("refresh — webhook DLQ: sets non-zero age when QUEUED entries exist")
    void testRefresh_updatesWebhookOldestAge() {
        LocalDateTime twoHoursAgo = LocalDateTime.now().minusHours(2);
        WebhookDlqEntry entry = WebhookDlqEntry.builder()
                .id(1L)
                .deliveryId(10L)
                .endpointId(5L)
                .eventType("PAYMENT_SUCCEEDED")
                .payload("{}")
                .signature("sig")
                .originalAttemptCount(3)
                .status(WebhookDlqStatus.QUEUED)
                .build();
        // Set createdAt reflectively since @CreationTimestamp manages it
        entry = WebhookDlqEntry.builder()
                .id(1L)
                .deliveryId(10L)
                .endpointId(5L)
                .eventType("PAYMENT_SUCCEEDED")
                .payload("{}")
                .signature("sig")
                .originalAttemptCount(3)
                .status(WebhookDlqStatus.QUEUED)
                .createdAt(twoHoursAgo)
                .build();

        when(dlmRepo.findOldestCreatedAt()).thenReturn(List.of());
        when(webhookDlqRepo.findByStatus(WebhookDlqStatus.QUEUED)).thenReturn(List.of(entry));

        dlqAgeMetrics.refresh();

        long ageSeconds = dlqAgeMetrics.oldestWebhookDlqAgeSeconds.get();
        assertThat(ageSeconds).isBetween(7100L, 7300L); // ~7200 seconds with tolerance
    }

    // ── testRefresh_noEntries_setsZero ───────────────────────────────────────

    @Test
    @DisplayName("refresh — outbox DLQ: sets zero when no entries exist")
    void testRefresh_outboxNoEntries_setsZero() {
        when(dlmRepo.findOldestCreatedAt()).thenReturn(List.of());
        when(webhookDlqRepo.findByStatus(WebhookDlqStatus.QUEUED)).thenReturn(List.of());

        dlqAgeMetrics.refresh();

        assertThat(dlqAgeMetrics.oldestOutboxDlqAgeSeconds.get()).isEqualTo(0L);
    }

    @Test
    @DisplayName("refresh — webhook DLQ: sets zero when no QUEUED entries exist")
    void testRefresh_webhookNoEntries_setsZero() {
        when(dlmRepo.findOldestCreatedAt()).thenReturn(List.of());
        when(webhookDlqRepo.findByStatus(WebhookDlqStatus.QUEUED)).thenReturn(List.of());

        dlqAgeMetrics.refresh();

        assertThat(dlqAgeMetrics.oldestWebhookDlqAgeSeconds.get()).isEqualTo(0L);
    }

    // ── testGaugeMeterRegistered ─────────────────────────────────────────────

    @Test
    @DisplayName("registerMetrics — gauges are registered in meter registry")
    void testGaugeMeterRegistered() {
        assertThat(meterRegistry.find("dlq.outbox.oldest.age.seconds").gauge()).isNotNull();
        assertThat(meterRegistry.find("dlq.webhook.oldest.age.seconds").gauge()).isNotNull();
    }
}
