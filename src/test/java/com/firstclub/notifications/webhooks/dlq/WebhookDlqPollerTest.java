package com.firstclub.notifications.webhooks.dlq;

import com.firstclub.notifications.webhooks.dlq.repository.WebhookDlqRepository;
import com.firstclub.notifications.webhooks.dlq.scheduler.WebhookDlqPoller;
import com.firstclub.notifications.webhooks.dlq.service.WebhookDlqService;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookDeliveryStatus;
import com.firstclub.notifications.webhooks.repository.MerchantWebhookDeliveryRepository;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("WebhookDlqPoller Unit Tests")
class WebhookDlqPollerTest {

    @Mock private MerchantWebhookDeliveryRepository deliveryRepository;
    @Mock private WebhookDlqRepository              dlqRepository;
    @Mock private WebhookDlqService                 dlqService;

    private WebhookDlqPoller poller;

    @BeforeEach
    void setUp() {
        poller = new WebhookDlqPoller(deliveryRepository, dlqRepository, dlqService);
    }

    // ─── No work ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("No-op paths")
    class NoOp {

        @Test
        @DisplayName("does nothing when no GAVE_UP deliveries exist")
        void noGaveUpDeliveries() {
            when(deliveryRepository.findIdsByStatus(
                    eq(MerchantWebhookDeliveryStatus.GAVE_UP), any(PageRequest.class)))
                    .thenReturn(Collections.emptyList());

            poller.sweepGaveUpDeliveries();

            verify(dlqService, never()).ingest(anyLong());
        }

        @Test
        @DisplayName("does nothing when all GAVE_UP deliveries already ingested")
        void allAlreadyIngested() {
            when(deliveryRepository.findIdsByStatus(
                    eq(MerchantWebhookDeliveryStatus.GAVE_UP), any(PageRequest.class)))
                    .thenReturn(List.of(1L, 2L, 3L));
            when(dlqRepository.findExistingDeliveryIds(List.of(1L, 2L, 3L)))
                    .thenReturn(List.of(1L, 2L, 3L));

            poller.sweepGaveUpDeliveries();

            verify(dlqService, never()).ingest(anyLong());
        }
    }

    // ─── Normal sweep ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Normal sweep")
    class NormalSweep {

        @Test
        @DisplayName("ingests new GAVE_UP deliveries not already in DLQ")
        void ingestsNewDeliveries() {
            when(deliveryRepository.findIdsByStatus(
                    eq(MerchantWebhookDeliveryStatus.GAVE_UP), any(PageRequest.class)))
                    .thenReturn(List.of(1L, 2L, 3L));
            when(dlqRepository.findExistingDeliveryIds(List.of(1L, 2L, 3L)))
                    .thenReturn(List.of(1L));

            poller.sweepGaveUpDeliveries();

            verify(dlqService).ingest(2L);
            verify(dlqService).ingest(3L);
            verify(dlqService, never()).ingest(1L);
        }

        @Test
        @DisplayName("ingests all when none already in DLQ")
        void ingestsAllWhenNoneExist() {
            when(deliveryRepository.findIdsByStatus(
                    eq(MerchantWebhookDeliveryStatus.GAVE_UP), any(PageRequest.class)))
                    .thenReturn(List.of(10L, 20L));
            when(dlqRepository.findExistingDeliveryIds(List.of(10L, 20L)))
                    .thenReturn(Collections.emptyList());

            poller.sweepGaveUpDeliveries();

            verify(dlqService).ingest(10L);
            verify(dlqService).ingest(20L);
        }

        @Test
        @DisplayName("queries at most BATCH_SIZE deliveries per run")
        void respectsBatchSize() {
            when(deliveryRepository.findIdsByStatus(
                    eq(MerchantWebhookDeliveryStatus.GAVE_UP), any(PageRequest.class)))
                    .thenReturn(Collections.emptyList());

            poller.sweepGaveUpDeliveries();

            verify(deliveryRepository).findIdsByStatus(
                    eq(MerchantWebhookDeliveryStatus.GAVE_UP),
                    argThat(p -> p.getPageSize() == 100));
        }
    }

    // ─── Error isolation ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("Error isolation")
    class ErrorIsolation {

        @Test
        @DisplayName("continues ingesting remaining deliveries when one ingest fails")
        void continuesOnIngestFailure() {
            when(deliveryRepository.findIdsByStatus(
                    eq(MerchantWebhookDeliveryStatus.GAVE_UP), any(PageRequest.class)))
                    .thenReturn(List.of(1L, 2L, 3L));
            when(dlqRepository.findExistingDeliveryIds(List.of(1L, 2L, 3L)))
                    .thenReturn(Collections.emptyList());
            doThrow(new RuntimeException("db error")).when(dlqService).ingest(1L);

            poller.sweepGaveUpDeliveries();

            // 2 and 3 must still be attempted despite 1 failing
            verify(dlqService).ingest(1L);
            verify(dlqService).ingest(2L);
            verify(dlqService).ingest(3L);
        }

        @Test
        @DisplayName("does not rethrow exceptions from failed individual ingests")
        void doesNotPropagateIngestExceptions() {
            when(deliveryRepository.findIdsByStatus(
                    eq(MerchantWebhookDeliveryStatus.GAVE_UP), any(PageRequest.class)))
                    .thenReturn(List.of(99L));
            when(dlqRepository.findExistingDeliveryIds(anyList()))
                    .thenReturn(Collections.emptyList());
            doThrow(new RuntimeException("catastrophic")).when(dlqService).ingest(99L);

            assertThatCode(() -> poller.sweepGaveUpDeliveries()).doesNotThrowAnyException();
        }
    }
}
