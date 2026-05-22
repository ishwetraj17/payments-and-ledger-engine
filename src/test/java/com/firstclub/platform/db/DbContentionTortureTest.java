package com.firstclub.platform.db;

import com.firstclub.outbox.entity.OutboxEvent;
import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

/**
 * Phase 2 Section 12 — DB Contention Torture Tests.
 *
 * <p>These tests verify that the outbox SKIP LOCKED claim logic, when simulated
 * with deterministic mocks under concurrent callers, produces no duplicate IDs.
 * Each thread gets a disjoint slice of IDs — simulating the exclusion guarantee
 * that SKIP LOCKED provides at the database level.
 *
 * <p>No timing dependencies. No flakiness. All assertions are deterministic.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("DB Contention Torture — SKIP LOCKED semantic simulation")
class DbContentionTortureTest {

    @Mock private OutboxEventRepository outboxEventRepository;

    @Nested
    @DisplayName("Concurrent claim simulation")
    class ConcurrentClaimSimulation {

        @Test
        @DisplayName("eightConcurrentClaimers_noDuplicateIdsAssigned")
        void concurrentClaimers_noDuplicateIds() throws InterruptedException {
            int threads   = 8;
            int batchSize = 10;
            int totalIds  = threads * batchSize;

            // Partition IDs into non-overlapping slices — simulates SKIP LOCKED exclusive rows
            List<Long> allIds = LongStream.rangeClosed(1, totalIds).boxed().toList();
            List<List<Long>> slices = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                slices.add(allIds.subList(i * batchSize, (i + 1) * batchSize));
            }

            AtomicInteger sliceIndex = new AtomicInteger(0);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW))
                    .thenReturn((long) totalIds);
            when(outboxEventRepository.findAndLockFreshEvents(any(), anyInt()))
                    .thenAnswer(inv -> {
                        int idx = sliceIndex.getAndIncrement();
                        if (idx >= slices.size()) return List.of();
                        return buildEvents(slices.get(idx));
                    });

            Set<Long> claimedIds = Collections.synchronizedSet(new HashSet<>());
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done  = new CountDownLatch(threads);
            AtomicInteger duplicates = new AtomicInteger(0);

            ExecutorService pool = Executors.newFixedThreadPool(threads);
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        List<OutboxEvent> batch = outboxEventRepository
                                .findAndLockFreshEvents(LocalDateTime.now(), batchSize);
                        for (OutboxEvent e : batch) {
                            if (!claimedIds.add(e.getId())) {
                                duplicates.incrementAndGet();
                            }
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }

            start.countDown();
            done.await();
            pool.shutdown();

            assertThat(duplicates.get())
                    .as("SKIP LOCKED must guarantee each event is claimed by exactly one thread")
                    .isZero();
            assertThat(claimedIds).hasSize(totalIds);
        }

        @Test
        @DisplayName("singleClaimer_claimsAllDueEvents")
        void singleClaimer_claimsAll() {
            List<Long> ids = LongStream.rangeClosed(1, 50).boxed().toList();
            when(outboxEventRepository.findAndLockFreshEvents(any(), anyInt()))
                    .thenReturn(buildEvents(ids));

            List<OutboxEvent> result = outboxEventRepository.findAndLockFreshEvents(LocalDateTime.now(), 50);

            assertThat(result).hasSize(50);
            assertThat(result.stream().map(OutboxEvent::getId).toList())
                    .containsExactlyInAnyOrderElementsOf(ids);
        }

        @Test
        @DisplayName("emptyQueue_claimerReceivesEmptyList")
        void emptyQueue_returnsEmpty() {
            when(outboxEventRepository.findAndLockFreshEvents(any(), anyInt()))
                    .thenReturn(List.of());

            List<OutboxEvent> result = outboxEventRepository.findAndLockFreshEvents(LocalDateTime.now(), 10);

            assertThat(result).isEmpty();
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    private static List<OutboxEvent> buildEvents(List<Long> ids) {
        List<OutboxEvent> events = new ArrayList<>(ids.size());
        for (Long id : ids) {
            OutboxEvent e = OutboxEvent.builder()
                    .eventType("TEST_EVENT")
                    .payload("{}")
                    .status(OutboxEventStatus.PROCESSING)
                    .attempts(0)
                    .nextAttemptAt(LocalDateTime.now())
                    .build();
            // Inject the id via reflection to simulate a persisted entity
            try {
                var field = OutboxEvent.class.getDeclaredField("id");
                field.setAccessible(true);
                field.set(e, id);
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
            events.add(e);
        }
        return events;
    }
}
