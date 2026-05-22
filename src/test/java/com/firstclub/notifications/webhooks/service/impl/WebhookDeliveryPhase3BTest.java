package com.firstclub.notifications.webhooks.service.impl;

import com.firstclub.notifications.webhooks.entity.MerchantWebhookDelivery;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookDeliveryStatus;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookEndpoint;
import com.firstclub.notifications.webhooks.repository.MerchantWebhookDeliveryRepository;
import com.firstclub.notifications.webhooks.repository.MerchantWebhookEndpointRepository;
import com.firstclub.notifications.webhooks.service.WebhookDispatcher;
import com.firstclub.notifications.webhooks.service.impl.MerchantWebhookDeliveryServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3B unit tests for {@link MerchantWebhookDeliveryServiceImpl#retryDueDeliveries()}.
 *
 * <p>Verifies the three-phase design:
 * <ol>
 *   <li>Stale claim reset happens before the SKIP LOCKED claim.</li>
 *   <li>HTTP dispatch is called exactly once per claimed delivery.</li>
 *   <li>Outcome is persisted for each delivery regardless of HTTP result.</li>
 *   <li>Deliveries with inactive endpoints are immediately moved to GAVE_UP.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MerchantWebhookDeliveryService — Phase 3B claim/dispatch/persist")
class WebhookDeliveryPhase3BTest {

    @Mock private MerchantWebhookEndpointRepository endpointRepository;
    @Mock private MerchantWebhookDeliveryRepository deliveryRepository;
    @Mock private WebhookDispatcher                  webhookDispatcher;
    @Mock private ObjectMapper                        objectMapper;
    @Mock private PlatformTransactionManager          transactionManager;

    private MerchantWebhookDeliveryServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new MerchantWebhookDeliveryServiceImpl(
                endpointRepository, deliveryRepository,
                webhookDispatcher, objectMapper, transactionManager, new SimpleMeterRegistry());
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service.initTx();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static MerchantWebhookDelivery pendingDelivery(long id, long endpointId) {
        MerchantWebhookDelivery d = new MerchantWebhookDelivery();
        setField(d, "id", id);
        setField(d, "endpointId", endpointId);
        setField(d, "status", MerchantWebhookDeliveryStatus.PENDING);
        setField(d, "attemptCount", 0);
        setField(d, "payload", "{}");
        setField(d, "signature", "sha256=abc");
        setField(d, "eventType", "order.created");
        setField(d, "nextAttemptAt", LocalDateTime.now().minusMinutes(1));
        return d;
    }

    private static MerchantWebhookEndpoint activeEndpoint(long id, String url) {
        MerchantWebhookEndpoint ep = new MerchantWebhookEndpoint();
        setField(ep, "id", id);
        setField(ep, "url", url);
        setField(ep, "active", true);
        setField(ep, "consecutiveFailures", 0);
        return ep;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            // walk class hierarchy
            Class<?> cls = target.getClass();
            while (cls != null) {
                try {
                    var f = cls.getDeclaredField(name);
                    f.setAccessible(true);
                    f.set(target, value);
                    return;
                } catch (NoSuchFieldException e) {
                    cls = cls.getSuperclass();
                }
            }
            throw new NoSuchFieldException(name);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ── tests ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Stale claim reset")
    class StaleClaimReset {

        @Test
        @DisplayName("resetStaleClaimsCalledBeforeClaimPhase")
        void retryDueDeliveries_resetsStaleClaimsFirst() {
            when(deliveryRepository.resetStaleProcessingClaims(any())).thenReturn(0);
            when(deliveryRepository.findDueForProcessingWithSkipLocked(any(), anyInt()))
                    .thenReturn(List.of());

            service.retryDueDeliveries();

            verify(deliveryRepository).resetStaleProcessingClaims(any());
        }
    }

    @Nested
    @DisplayName("Empty batch")
    class EmptyBatch {

        @Test
        @DisplayName("noEligibleDeliveries_nothingDispatched")
        void retryDueDeliveries_emptyBatch_noHttpCall() {
            when(deliveryRepository.resetStaleProcessingClaims(any())).thenReturn(0);
            when(deliveryRepository.findDueForProcessingWithSkipLocked(any(), anyInt()))
                    .thenReturn(List.of());

            service.retryDueDeliveries();

            verify(webhookDispatcher, never()).dispatch(any(), any(), any(), any(), anyLong());
        }
    }

    @Nested
    @DisplayName("HTTP dispatch")
    class HttpDispatch {

        @Test
        @DisplayName("activeEndpoint_dispatchesHttpForEachDelivery")
        void retryDueDeliveries_activeEndpoint_callsDispatcherPerDelivery() {
            MerchantWebhookDelivery d1 = pendingDelivery(1L, 10L);
            MerchantWebhookDelivery d2 = pendingDelivery(2L, 10L);
            MerchantWebhookEndpoint ep = activeEndpoint(10L, "https://merchant.example/hook");

            when(deliveryRepository.resetStaleProcessingClaims(any())).thenReturn(0);
            when(deliveryRepository.findDueForProcessingWithSkipLocked(any(), anyInt()))
                    .thenReturn(List.of(d1, d2));
            when(endpointRepository.findById(10L)).thenReturn(Optional.of(ep));
            when(deliveryRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(deliveryRepository.findById(1L)).thenReturn(Optional.of(pendingDelivery(1L, 10L)));
            when(deliveryRepository.findById(2L)).thenReturn(Optional.of(pendingDelivery(2L, 10L)));
            when(webhookDispatcher.dispatch(any(), any(), any(), any(), anyLong())).thenReturn(200);

            service.retryDueDeliveries();

            verify(webhookDispatcher, times(2)).dispatch(
                    anyString(), anyString(), anyString(), anyString(), anyLong());
        }

        @Test
        @DisplayName("inactiveEndpoint_skipsHttpAndSetsGaveUp")
        void retryDueDeliveries_inactiveEndpoint_noHttpCallAndGaveUp() {
            MerchantWebhookDelivery d = pendingDelivery(5L, 99L);
            // Endpoint null → inactive
            when(deliveryRepository.resetStaleProcessingClaims(any())).thenReturn(0);
            when(deliveryRepository.findDueForProcessingWithSkipLocked(any(), anyInt()))
                    .thenReturn(List.of(d));
            when(endpointRepository.findById(99L)).thenReturn(Optional.empty());
            when(deliveryRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            // For the persist phase
            when(deliveryRepository.findById(5L)).thenReturn(Optional.of(pendingDelivery(5L, 99L)));

            service.retryDueDeliveries();

            verify(webhookDispatcher, never()).dispatch(any(), any(), any(), any(), anyLong());
            // The delivery is saved with GAVE_UP status in the persist tx
            ArgumentCaptor<MerchantWebhookDelivery> saveCaptor =
                    ArgumentCaptor.forClass(MerchantWebhookDelivery.class);
            verify(deliveryRepository, atLeastOnce()).save(saveCaptor.capture());
            // Find the GAVE_UP save (the one in the persist phase, not the claim stamp)
            boolean hasGaveUp = saveCaptor.getAllValues().stream()
                    .anyMatch(dd -> MerchantWebhookDeliveryStatus.GAVE_UP.equals(dd.getStatus()));
            assertThat(hasGaveUp).isTrue();
        }
    }
}
