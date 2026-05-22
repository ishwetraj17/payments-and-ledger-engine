package com.firstclub.outbox.shard;

import com.firstclub.outbox.repository.OutboxEventRepository;
import com.firstclub.outbox.service.OutboxService;
import com.firstclub.outbox.throttle.OutboxBacklogGuard;
import com.firstclub.outbox.throttle.OutboxDispatchThrottle;
import com.firstclub.platform.overload.SystemOverloadGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OutboxShardedPollerTest {

    @Mock OutboxEventRepository  outboxEventRepository;
    @Mock OutboxService          outboxService;
    @Mock OutboxDispatchThrottle throttle;
    @Mock SystemOverloadGuard    overloadGuard;
    @Mock OutboxBacklogGuard     backlogGuard;

    SimpleMeterRegistry   registry;
    OutboxShardRouter     shardRouter;
    OutboxShardedPoller   poller;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        shardRouter = new OutboxShardRouter(registry);
        shardRouter.shardCount = 4;
        shardRouter.registerMetrics();

        poller = new OutboxShardedPoller(outboxEventRepository, outboxService, shardRouter, throttle, overloadGuard, backlogGuard, registry);
        poller.perTypeBatchSize = 25;
        poller.registerMetrics();
        // Defaults: throttle not active, no overload, normal backlog pressure
        when(throttle.isThrottled(any())).thenReturn(false);
        when(overloadGuard.shouldRunBatchWork()).thenReturn(true);
        when(backlogGuard.adaptiveBatchMultiplier()).thenReturn(1);
    }

    @Test
    void pollShards_noActiveTypes_doesNothing() {
        when(outboxEventRepository.findDistinctAggregateTypesInNewQueue()).thenReturn(List.of());

        poller.pollShards();

        verify(outboxEventRepository, never()).findAndLockFreshEventsByAggregateType(any(), anyString(), anyInt());
        assertThat(registry.find("outbox.shard.polls.total").counter().count()).isEqualTo(1.0);
    }

    @Test
    void pollShards_withActiveTypes_queriesEachType() {
        when(outboxEventRepository.findDistinctAggregateTypesInNewQueue())
                .thenReturn(List.of("PAYMENT", "SUBSCRIPTION"));
        when(outboxEventRepository.findAndLockFreshEventsByAggregateType(any(), anyString(), anyInt()))
                .thenReturn(List.of());

        poller.pollShards();

        // One query per aggregate type
        verify(outboxEventRepository, org.mockito.Mockito.times(2))
                .findAndLockFreshEventsByAggregateType(any(), anyString(), anyInt());
    }

    @Test
    void lockSlice_emptyQueue_returnsEmptyList() {
        when(outboxEventRepository.findAndLockFreshEventsByAggregateType(any(), anyString(), anyInt()))
                .thenReturn(List.of());

        List<Long> ids = poller.lockSlice("PAYMENT");

        assertThat(ids).isEmpty();
        verify(outboxEventRepository, never()).saveAll(any());
    }

    @Test
    void pollShards_incrementsPollCounter() {
        when(outboxEventRepository.findDistinctAggregateTypesInNewQueue()).thenReturn(List.of());

        poller.pollShards();
        poller.pollShards();

        assertThat(registry.find("outbox.shard.polls.total").counter().count()).isEqualTo(2.0);
    }

    @Test
    void pollShards_skipsWhenOverloaded() {
        when(overloadGuard.shouldRunBatchWork()).thenReturn(false);

        poller.pollShards();

        verify(outboxEventRepository, never()).findDistinctAggregateTypesInNewQueue();
    }

    @Test
    void shardMetrics_registeredOnInit() {
        assertThat(registry.find("outbox.shard.polls.total").counter()).isNotNull();
        assertThat(registry.find("outbox.shard.events.dispatched.total").counter()).isNotNull();
    }

    @Test
    void pollShards_elevatedBacklogPressure_usesLargerBatch() {
        when(backlogGuard.adaptiveBatchMultiplier()).thenReturn(2);
        when(backlogGuard.currentPressureLevel()).thenReturn(1);
        when(outboxEventRepository.findDistinctAggregateTypesInNewQueue())
                .thenReturn(List.of("PAYMENT"));
        when(outboxEventRepository.findAndLockFreshEventsByAggregateType(any(), anyString(), anyInt()))
                .thenReturn(List.of());

        poller.pollShards();

        // Effective batch should be perTypeBatchSize (25) * multiplier (2) = 50
        verify(outboxEventRepository).findAndLockFreshEventsByAggregateType(any(), eq("PAYMENT"), eq(50));
    }
}
