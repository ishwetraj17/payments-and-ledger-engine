package com.firstclub.notifications.webhooks.dlq;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;
import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry.WebhookDlqStatus;
import com.firstclub.notifications.webhooks.dlq.repository.WebhookDlqRepository;
import com.firstclub.notifications.webhooks.dlq.service.WebhookDlqService.DlqSummary;
import com.firstclub.notifications.webhooks.dlq.service.impl.WebhookDlqServiceImpl;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookDelivery;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookDeliveryStatus;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookEndpoint;
import com.firstclub.notifications.webhooks.repository.MerchantWebhookDeliveryRepository;
import com.firstclub.notifications.webhooks.repository.MerchantWebhookEndpointRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("WebhookDlqService Unit Tests")
@SuppressWarnings("null") // Mockito thenAnswer lambdas return @Nullable but repos declare @NonNull
class WebhookDlqServiceTest {

    @Mock private WebhookDlqRepository               dlqRepository;
    @Mock private MerchantWebhookDeliveryRepository  deliveryRepository;
    @Mock private MerchantWebhookEndpointRepository  endpointRepository;
    @Mock private com.firstclub.payments.dlq.PoisonMessageClassifier poisonMessageClassifier;

    private SimpleMeterRegistry meterRegistry;
    private WebhookDlqServiceImpl service;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        service = new WebhookDlqServiceImpl(dlqRepository, deliveryRepository, endpointRepository, meterRegistry, poisonMessageClassifier);
        ReflectionTestUtils.invokeMethod(service, "init");

        // default: endpoint belongs to merchant 42
        MerchantWebhookEndpoint endpoint = new MerchantWebhookEndpoint();
        endpoint.setMerchantId(42L);
        lenient().when(endpointRepository.findById(anyLong())).thenReturn(Optional.of(endpoint));
    }

    // ─── ingest ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("ingest()")
    class Ingest {

        @Test
        @DisplayName("creates DLQ entry for GAVE_UP delivery")
        void createsEntry() {
            MerchantWebhookDelivery delivery = gaveUpDelivery(1L);
            when(dlqRepository.findByDeliveryId(1L)).thenReturn(Optional.empty());
            when(deliveryRepository.findById(1L)).thenReturn(Optional.of(delivery));
            when(dlqRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.ingest(1L);

            ArgumentCaptor<WebhookDlqEntry> captor = ArgumentCaptor.forClass(WebhookDlqEntry.class);
            verify(dlqRepository).save(captor.capture());
            WebhookDlqEntry saved = captor.getValue();
            assertThat(saved.getDeliveryId()).isEqualTo(1L);
            assertThat(saved.getStatus()).isEqualTo(WebhookDlqStatus.QUEUED);
            assertThat(saved.getReplayCount()).isZero();
            assertThat(saved.getMerchantId()).isEqualTo(42L);
            assertThat(meterRegistry.counter("webhook.dlq.ingest.total").count()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("no-ops when DLQ entry already exists for delivery")
        void idempotentWhenAlreadyIngested() {
            when(dlqRepository.findByDeliveryId(1L)).thenReturn(Optional.of(new WebhookDlqEntry()));

            service.ingest(1L);

            verify(dlqRepository, never()).save(any());
            assertThat(meterRegistry.counter("webhook.dlq.ingest.total").count()).isZero();
        }

        @Test
        @DisplayName("no-ops when delivery not found")
        void noOpWhenDeliveryMissing() {
            when(dlqRepository.findByDeliveryId(1L)).thenReturn(Optional.empty());
            when(deliveryRepository.findById(1L)).thenReturn(Optional.empty());

            service.ingest(1L);

            verify(dlqRepository, never()).save(any());
        }

        @Test
        @DisplayName("no-ops when delivery is not GAVE_UP")
        void noOpWhenNotGaveUp() {
            MerchantWebhookDelivery delivery = gaveUpDelivery(1L);
            delivery.setStatus(MerchantWebhookDeliveryStatus.FAILED);
            when(dlqRepository.findByDeliveryId(1L)).thenReturn(Optional.empty());
            when(deliveryRepository.findById(1L)).thenReturn(Optional.of(delivery));

            service.ingest(1L);

            verify(dlqRepository, never()).save(any());
        }

        @Test
        @DisplayName("copies payload and eventType from original delivery")
        void copiesFields() {
            MerchantWebhookDelivery delivery = gaveUpDelivery(5L);
            delivery.setPayload("{\"amount\":100}");
            delivery.setEventType("payment.succeeded");
            delivery.setSignature("sig-abc");
            delivery.setLastError("timeout after 30s");
            delivery.setLastResponseCode(503);
            delivery.setAttemptCount(5);

            when(dlqRepository.findByDeliveryId(5L)).thenReturn(Optional.empty());
            when(deliveryRepository.findById(5L)).thenReturn(Optional.of(delivery));
            when(dlqRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.ingest(5L);

            ArgumentCaptor<WebhookDlqEntry> captor = ArgumentCaptor.forClass(WebhookDlqEntry.class);
            verify(dlqRepository).save(captor.capture());
            WebhookDlqEntry saved = captor.getValue();
            assertThat(saved.getPayload()).isEqualTo("{\"amount\":100}");
            assertThat(saved.getEventType()).isEqualTo("payment.succeeded");
            assertThat(saved.getSignature()).isEqualTo("sig-abc");
            assertThat(saved.getFailureReason()).isEqualTo("timeout after 30s");
            assertThat(saved.getLastResponseCode()).isEqualTo(503);
            assertThat(saved.getOriginalAttemptCount()).isEqualTo(5);
        }

        @Test
        @DisplayName("merchantId is null when endpoint not found")
        void merchantIdNullWhenEndpointMissing() {
            MerchantWebhookDelivery delivery = gaveUpDelivery(9L);
            when(dlqRepository.findByDeliveryId(9L)).thenReturn(Optional.empty());
            when(deliveryRepository.findById(9L)).thenReturn(Optional.of(delivery));
            when(endpointRepository.findById(anyLong())).thenReturn(Optional.empty());
            when(dlqRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.ingest(9L);

            ArgumentCaptor<WebhookDlqEntry> captor = ArgumentCaptor.forClass(WebhookDlqEntry.class);
            verify(dlqRepository).save(captor.capture());
            assertThat(captor.getValue().getMerchantId()).isNull();
        }
    }

    // ─── replay ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("replay()")
    class Replay {

        @Test
        @DisplayName("creates new PENDING delivery and increments replayCount")
        void createsNewDelivery() {
            WebhookDlqEntry entry = queuedEntry(10L);
            when(dlqRepository.findById(10L)).thenReturn(Optional.of(entry));
            when(dlqRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(deliveryRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            WebhookDlqEntry result = service.replay(10L);

            ArgumentCaptor<MerchantWebhookDelivery> deliveryCap =
                    ArgumentCaptor.forClass(MerchantWebhookDelivery.class);
            verify(deliveryRepository).save(deliveryCap.capture());
            MerchantWebhookDelivery newDelivery = deliveryCap.getValue();
            assertThat(newDelivery.getStatus()).isEqualTo(MerchantWebhookDeliveryStatus.PENDING);
            assertThat(newDelivery.getAttemptCount()).isZero();

            assertThat(result.getReplayCount()).isEqualTo(1);
            assertThat(result.getStatus()).isEqualTo(WebhookDlqStatus.REPLAYED);
            assertThat(meterRegistry.counter("webhook.dlq.replay.total").count()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("marks POISONED when replayCount reaches MAX_REPLAYS")
        void poisonsAtMaxReplays() {
            WebhookDlqEntry entry = queuedEntry(11L);
            entry.setReplayCount(WebhookDlqEntry.MAX_REPLAYS - 1);
            when(dlqRepository.findById(11L)).thenReturn(Optional.of(entry));
            when(dlqRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(deliveryRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            WebhookDlqEntry result = service.replay(11L);

            assertThat(result.getStatus()).isEqualTo(WebhookDlqStatus.POISONED);
            assertThat(result.getReplayCount()).isEqualTo(WebhookDlqEntry.MAX_REPLAYS);
            assertThat(meterRegistry.counter("webhook.dlq.poisoned.total").count()).isEqualTo(1.0);
            assertThat(meterRegistry.counter("webhook.dlq.replay.total").count()).isZero();
        }

        @Test
        @DisplayName("throws when entry not found")
        void throwsWhenNotFound() {
            when(dlqRepository.findById(99L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.replay(99L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("99");
        }

        @Test
        @DisplayName("throws when entry is POISONED")
        void throwsWhenPoisoned() {
            WebhookDlqEntry entry = queuedEntry(12L);
            entry.setStatus(WebhookDlqStatus.POISONED);
            when(dlqRepository.findById(12L)).thenReturn(Optional.of(entry));

            assertThatThrownBy(() -> service.replay(12L))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("POISONED");
        }

        @Test
        @DisplayName("throws when entry is already RESOLVED")
        void throwsWhenResolved() {
            WebhookDlqEntry entry = queuedEntry(13L);
            entry.setStatus(WebhookDlqStatus.RESOLVED);
            when(dlqRepository.findById(13L)).thenReturn(Optional.of(entry));

            assertThatThrownBy(() -> service.replay(13L))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("RESOLVED");
        }

        @Test
        @DisplayName("REPLAYED entry can be replayed again before MAX_REPLAYS")
        void replayedEntryCanBeReplayedAgain() {
            WebhookDlqEntry entry = queuedEntry(14L);
            entry.setStatus(WebhookDlqStatus.REPLAYED);
            entry.setReplayCount(1);
            when(dlqRepository.findById(14L)).thenReturn(Optional.of(entry));
            when(dlqRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(deliveryRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            WebhookDlqEntry result = service.replay(14L);

            assertThat(result.getReplayCount()).isEqualTo(2);
            assertThat(result.getStatus()).isEqualTo(WebhookDlqStatus.REPLAYED);
        }
    }

    // ─── list / summary ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("list() and summary()")
    class ListAndSummary {

        @Test
        @DisplayName("list() delegates to repository search with parsed status")
        void listDelegatesToSearch() {
            when(dlqRepository.search(eq(42L), eq(WebhookDlqStatus.QUEUED), any(Pageable.class)))
                    .thenReturn(List.of(queuedEntry(1L)));

            List<WebhookDlqEntry> result = service.list(42L, "QUEUED", 10);

            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("list() passes null status when not provided")
        void listNullStatus() {
            when(dlqRepository.search(isNull(), isNull(), any(Pageable.class)))
                    .thenReturn(List.of());

            service.list(null, null, 50);

            verify(dlqRepository).search(isNull(), isNull(), any(Pageable.class));
        }

        @Test
        @DisplayName("list() caps effective limit at 500")
        void listCapsLimit() {
            when(dlqRepository.search(any(), any(), any(Pageable.class))).thenReturn(List.of());

            service.list(null, null, 9999);

            ArgumentCaptor<Pageable> cap = ArgumentCaptor.forClass(Pageable.class);
            verify(dlqRepository).search(any(), any(), cap.capture());
            assertThat(cap.getValue().getPageSize()).isEqualTo(500);
        }

        @Test
        @DisplayName("summary() returns per-status counts")
        void summaryReturnsCounts() {
            when(dlqRepository.countByStatus(WebhookDlqStatus.QUEUED)).thenReturn(3L);
            when(dlqRepository.countByStatus(WebhookDlqStatus.REPLAYED)).thenReturn(1L);
            when(dlqRepository.countByStatus(WebhookDlqStatus.POISONED)).thenReturn(2L);
            when(dlqRepository.countByStatus(WebhookDlqStatus.RESOLVED)).thenReturn(10L);

            DlqSummary summary = service.summary();

            assertThat(summary.queued()).isEqualTo(3);
            assertThat(summary.replayed()).isEqualTo(1);
            assertThat(summary.poisoned()).isEqualTo(2);
            assertThat(summary.resolved()).isEqualTo(10);
        }
    }

    // ─── resolve ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("resolve()")
    class Resolve {

        @Test
        @DisplayName("marks entry RESOLVED and increments counter")
        void marksResolved() {
            WebhookDlqEntry entry = queuedEntry(20L);
            when(dlqRepository.findById(20L)).thenReturn(Optional.of(entry));
            when(dlqRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.resolve(20L);

            assertThat(entry.getStatus()).isEqualTo(WebhookDlqStatus.RESOLVED);
            assertThat(meterRegistry.counter("webhook.dlq.resolved.total").count()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("throws when entry not found")
        void throwsWhenNotFound() {
            when(dlqRepository.findById(99L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.resolve(99L))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ─── Metrics gauge ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("Metrics")
    class Metrics {

        @Test
        @DisplayName("depth gauge reports QUEUED count from repository")
        void depthGaugeReadsFromRepo() {
            when(dlqRepository.countByStatus(WebhookDlqStatus.QUEUED)).thenReturn(7L);

            double gaugeValue = meterRegistry.get("webhook.dlq.depth").gauge().value();

            assertThat(gaugeValue).isEqualTo(7.0);
        }
    }

    // ─── helpers ─────────────────────────────────────────────────────────────

    private MerchantWebhookDelivery gaveUpDelivery(Long id) {
        MerchantWebhookDelivery d = new MerchantWebhookDelivery();
        d.setId(id);
        d.setEndpointId(100L);
        d.setStatus(MerchantWebhookDeliveryStatus.GAVE_UP);
        d.setEventType("payment.failed");
        d.setPayload("{}");
        d.setSignature("sig");
        d.setAttemptCount(3);
        return d;
    }

    private WebhookDlqEntry queuedEntry(Long id) {
        WebhookDlqEntry e = new WebhookDlqEntry();
        e.setId(id);
        e.setDeliveryId(id * 10);
        e.setEndpointId(100L);
        e.setMerchantId(42L);
        e.setEventType("payment.failed");
        e.setPayload("{}");
        e.setSignature("sig");
        e.setOriginalAttemptCount(3);
        e.setReplayCount(0);
        e.setStatus(WebhookDlqStatus.QUEUED);
        return e;
    }
}
