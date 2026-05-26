package com.firstclub.outbox.shard;

import com.firstclub.outbox.cdc.DualDeliveryCoordinator;
import com.firstclub.outbox.entity.OutboxEvent;
import com.firstclub.outbox.lease.OutboxLeaseHeartbeat;
import com.firstclub.outbox.repository.OutboxEventRepository;
import com.firstclub.outbox.service.OutboxService;
import com.firstclub.outbox.throttle.OutboxBacklogGuard;
import com.firstclub.outbox.throttle.OutboxDispatchThrottle;
import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.overload.SystemOverloadGuard;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Shard-aware outbox poller that dispatches events per aggregate type.
 *
 * <p>On each poll cycle the poller:
 * <ol>
 *   <li>Discovers active aggregate types in the NEW queue.</li>
 *   <li>For each type, locks a bounded batch using the shard-filtered SKIP LOCKED
 *       query, preventing any single type from monopolising the dispatch window.</li>
 *   <li>Processes events via {@link OutboxService#processSingleEvent(Long)}, each
 *       in its own {@code REQUIRES_NEW} transaction.</li>
 * </ol>
 *
 * <p>The existing {@link com.firstclub.outbox.scheduler.OutboxPoller} continues to
 * handle events with {@code null} aggregate_type (legacy / non-aggregate events).
 * This poller supplements it for aggregate-typed events.
 *
 * <h3>Per-aggregate dispatch budget</h3>
 * Each aggregate type gets at most {@code app.outbox.shard.per-type-batch-size}
 * events per cycle (default 25). This caps the blast radius of any one type.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxShardedPoller {

    private final OutboxEventRepository outboxEventRepository;
    private final OutboxService         outboxService;
    private final OutboxShardRouter     shardRouter;
    private final OutboxDispatchThrottle throttle;
    private final SystemOverloadGuard   overloadGuard;
    private final OutboxBacklogGuard    backlogGuard;
    private final MeterRegistry         meterRegistry;

    @Value("${app.outbox.shard.per-type-batch-size:25}")
    int perTypeBatchSize = 25;

    /** Optional — null when CDC package is not on classpath. */
    @Autowired(required = false)
    private DualDeliveryCoordinator dualDeliveryCoordinator;

    private Counter shardPollTotal;
    private Counter shardEventsDispatched;

    @PostConstruct
    void registerMetrics() {
        shardPollTotal = Counter.builder("outbox.shard.polls.total")
                .description("Total shard poller cycles")
                .register(meterRegistry);
        shardEventsDispatched = Counter.builder("outbox.shard.events.dispatched.total")
                .description("Total events dispatched by the sharded poller")
                .register(meterRegistry);
    }

    @Scheduled(fixedRate = 30_000, initialDelay = 15_000)
    @WorkloadBound(WorkloadType.OUTBOX)
    public void pollShards() {
        if (dualDeliveryCoordinator != null && !dualDeliveryCoordinator.shouldPollerProcess()) {
            log.debug("[SHARD-POLLER] Skipping — delivery mode is KAFKA_ONLY");
            return;
        }
        shardPollTotal.increment();
        if (!overloadGuard.shouldRunBatchWork()) {
            log.warn("[SHARD-POLLER] Skipping cycle — system overload (heap pressure)");
            return;
        }
        List<String> activeTypes = outboxEventRepository.findDistinctAggregateTypesInNewQueue();
        // Apply adaptive batch multiplier: expand per-type batch when backlog is aging
        int effectiveBatchSize = perTypeBatchSize * backlogGuard.adaptiveBatchMultiplier();
        if (activeTypes.isEmpty()) {
            return;
        }

        if (backlogGuard.adaptiveBatchMultiplier() > 1) {
            log.debug("[SHARD-POLLER] Backlog pressure level={}, effective batch={}",
                    backlogGuard.currentPressureLevel(), effectiveBatchSize);
        }

        for (String aggregateType : activeTypes) {
            if (throttle.isThrottled(aggregateType)) {
                log.debug("[SHARD-POLLER] Throttled — skipping type={}", aggregateType);
                continue;
            }
            try {
                processTypeSlice(aggregateType, effectiveBatchSize);
            } catch (Exception e) {
                log.error("[SHARD-POLLER] Unexpected error dispatching shard for type={}", aggregateType, e);
            }
        }
    }

    @Transactional
    protected List<Long> lockSlice(String aggregateType) {
        return lockSlice(aggregateType, perTypeBatchSize);
    }

    @Transactional
    protected List<Long> lockSlice(String aggregateType, int batchSize) {
        LocalDateTime now = LocalDateTime.now();
        List<OutboxEvent> events = outboxEventRepository
                .findAndLockFreshEventsByAggregateType(now, aggregateType, batchSize);

        if (events.isEmpty()) return List.of();

        String owner = OutboxLeaseHeartbeat.NODE_ID;
        LocalDateTime leaseExpiry = now.plusMinutes(OutboxLeaseHeartbeat.LEASE_DURATION_MINUTES);
        events.forEach(e -> {
            e.setStatus(OutboxEvent.OutboxEventStatus.PROCESSING);
            e.setProcessingStartedAt(now);
            e.setProcessingOwner(owner);
            e.setLeaseExpiresAt(leaseExpiry);
        });
        outboxEventRepository.saveAll(events);
        return events.stream().map(OutboxEvent::getId).toList();
    }

    private void processTypeSlice(String aggregateType, int batchSize) {
        List<Long> ids = lockSlice(aggregateType, batchSize);
        if (ids.isEmpty()) return;

        log.debug("[SHARD-POLLER] Locked {} event(s) for type={}", ids.size(), aggregateType);

        for (Long id : ids) {
            try {
                outboxService.processSingleEvent(id);
                shardEventsDispatched.increment();
                shardRouter.recordDispatched(aggregateType);
                throttle.recordSuccess(aggregateType);
                if (dualDeliveryCoordinator != null) {
                    dualDeliveryCoordinator.recordPollerDelivery();
                }
            } catch (Exception e) {
                log.error("[SHARD-POLLER] Error dispatching event id={} type={}", id, aggregateType, e);
                throttle.recordFailure(aggregateType);
            }
        }
    }
}
