package com.firstclub.outbox.scheduler;

import com.firstclub.outbox.cdc.DualDeliveryCoordinator;
import com.firstclub.outbox.cdc.OutboxDeliveryMode;
import com.firstclub.outbox.cdc.OutboxDeliveryProperties;
import com.firstclub.outbox.service.OutboxService;
import com.firstclub.outbox.throughput.AdaptiveOutboxBatchSizer;
import com.firstclub.outbox.throughput.OutboxThroughputMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * Verifies that OutboxPoller honours DualDeliveryCoordinator gating.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("OutboxPoller — DualDelivery gating")
class OutboxPollerDualDeliveryTest {

    @Mock private OutboxService              outboxService;
    @Mock private AdaptiveOutboxBatchSizer   batchSizer;
    @Mock private OutboxThroughputMetrics    throughputMetrics;

    private SimpleMeterRegistry registry;
    private OutboxPoller        poller;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        poller   = new OutboxPoller(outboxService, batchSizer, throughputMetrics);

        Counter stubCounter = Counter.builder("stub").register(registry);
        Timer   stubTimer   = Timer.builder("stub.timer").register(registry);
        when(throughputMetrics.getPollsTotal()).thenReturn(stubCounter);
        when(throughputMetrics.getItemsDispatched()).thenReturn(stubCounter);
        when(throughputMetrics.getPollDuration()).thenReturn(stubTimer);
        when(throughputMetrics.getMeterRegistry()).thenReturn(registry);
    }

    @Test
    @DisplayName("POLLING_ONLY mode — poller processes events normally")
    void pollingOnly_pollsNormally() {
        OutboxDeliveryProperties props = new OutboxDeliveryProperties();
        props.setMode(OutboxDeliveryMode.POLLING_ONLY);
        DualDeliveryCoordinator coordinator = new DualDeliveryCoordinator(props, registry);
        coordinator.registerMetrics();
        poller.dualDeliveryCoordinator = coordinator;

        when(batchSizer.currentBatch()).thenReturn(10);
        when(outboxService.lockDueEvents(anyInt())).thenReturn(List.of(1L, 2L));

        poller.poll();

        verify(outboxService).lockDueEvents(10);
    }

    @Test
    @DisplayName("KAFKA_ONLY mode — poller skips without querying outbox")
    void kafkaOnly_skipsPoll() {
        OutboxDeliveryProperties props = new OutboxDeliveryProperties();
        props.setMode(OutboxDeliveryMode.KAFKA_ONLY);
        DualDeliveryCoordinator coordinator = new DualDeliveryCoordinator(props, registry);
        coordinator.registerMetrics();
        poller.dualDeliveryCoordinator = coordinator;

        poller.poll();

        verify(outboxService, never()).lockDueEvents(anyInt());
    }

    @Test
    @DisplayName("DUAL mode — poller processes events (dual-delivery)")
    void dualMode_pollsNormally() {
        OutboxDeliveryProperties props = new OutboxDeliveryProperties();
        props.setMode(OutboxDeliveryMode.DUAL);
        DualDeliveryCoordinator coordinator = new DualDeliveryCoordinator(props, registry);
        coordinator.registerMetrics();
        poller.dualDeliveryCoordinator = coordinator;

        when(batchSizer.currentBatch()).thenReturn(10);
        when(outboxService.lockDueEvents(anyInt())).thenReturn(List.of());

        poller.poll();

        verify(outboxService).lockDueEvents(10);
    }

    @Test
    @DisplayName("null coordinator — poller works as before (no DualDeliveryCoordinator)")
    void nullCoordinator_pollsNormally() {
        poller.dualDeliveryCoordinator = null;

        when(batchSizer.currentBatch()).thenReturn(5);
        when(outboxService.lockDueEvents(anyInt())).thenReturn(List.of());

        poller.poll();

        verify(outboxService).lockDueEvents(5);
    }
}
