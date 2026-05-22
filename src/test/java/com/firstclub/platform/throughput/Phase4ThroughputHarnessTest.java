package com.firstclub.platform.throughput;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import com.firstclub.outbox.throughput.AdaptiveOutboxBatchSizer;
import com.firstclub.platform.idempotency.IdempotencyKeyRepository;
import com.firstclub.platform.retention.TableRetentionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Phase 4 throughput and concurrency tests.
 *
 * <p>These tests verify throughput-related properties under deterministic
 * conditions — no timing dependencies, no sleep, no flakiness. They use
 * controlled mock inputs to exercise:
 * <ul>
 *   <li>Adaptive batch sizer convergence under simulated backlog conditions.</li>
 *   <li>Retention service bounded-delete behavior under large simulated tables.</li>
 *   <li>Thread-safety of the adaptive batch sizer under concurrent callers.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("Phase 4 — Throughput Harness Tests")
class Phase4ThroughputHarnessTest {

    @Mock private OutboxEventRepository    outboxEventRepository;
    @Mock private IdempotencyKeyRepository idempotencyKeyRepository;
    @Mock private PlatformTransactionManager transactionManager;

    // ── Adaptive batch sizer convergence ─────────────────────────────────────

    @Nested
    @DisplayName("AdaptiveOutboxBatchSizer convergence")
    class BatchSizerConvergence {

        @Test
        @DisplayName("highBacklog_batchConvergesToMax")
        void highBacklogConvergesToMax() {
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(10_000L);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(0L);

            AdaptiveOutboxBatchSizer sizer =
                    new AdaptiveOutboxBatchSizer(outboxEventRepository, new SimpleMeterRegistry());
            sizer.registerMetrics();

            // Simulate 20 full-batch polls — should converge to MAX_BATCH
            for (int i = 0; i < 20; i++) {
                sizer.recordPollResult(sizer.currentBatch());
            }
            assertThat(sizer.currentBatch()).isEqualTo(AdaptiveOutboxBatchSizer.MAX_BATCH);
        }

        @Test
        @DisplayName("emptyQueue_batchConvergesToMin")
        void emptyQueueConvergesToMin() {
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(0L);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(0L);

            AdaptiveOutboxBatchSizer sizer =
                    new AdaptiveOutboxBatchSizer(outboxEventRepository, new SimpleMeterRegistry());
            sizer.registerMetrics();

            for (int i = 0; i < 20; i++) {
                sizer.recordPollResult(0); // always empty
            }
            assertThat(sizer.currentBatch()).isEqualTo(AdaptiveOutboxBatchSizer.MIN_BATCH);
        }

        @Test
        @DisplayName("concurrentCallers_neverExceedsBounds")
        void concurrentCallers_batchRemainsWithinBounds() throws InterruptedException {
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(5_000L);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(0L);

            AdaptiveOutboxBatchSizer sizer =
                    new AdaptiveOutboxBatchSizer(outboxEventRepository, new SimpleMeterRegistry());
            sizer.registerMetrics();

            int threads = 8;
            int iterations = 100;
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done  = new CountDownLatch(threads);
            AtomicInteger violations = new AtomicInteger(0);

            ExecutorService pool = Executors.newFixedThreadPool(threads);
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iterations; i++) {
                            sizer.recordPollResult(sizer.currentBatch());
                            int batch = sizer.currentBatch();
                            if (batch < AdaptiveOutboxBatchSizer.MIN_BATCH
                                    || batch > AdaptiveOutboxBatchSizer.MAX_BATCH) {
                                violations.incrementAndGet();
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }

            start.countDown();
            done.await();
            pool.shutdown();

            assertThat(violations.get())
                    .as("batch size must always remain within [MIN_BATCH, MAX_BATCH]")
                    .isZero();
        }
    }

    // ── Retention throughput bounds ───────────────────────────────────────────

    @Nested
    @DisplayName("TableRetentionService throughput bounds")
    class RetentionBounds {

        @Test
        @DisplayName("largeTable_deletionBoundedByMaxRowsPerRun")
        void largeTable_deletionBoundedAtMaxRowsPerRun() {
            when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

            TableRetentionService service = new TableRetentionService(
                    outboxEventRepository, idempotencyKeyRepository,
                    transactionManager, new SimpleMeterRegistry());
            service.init();

            // Simulate an infinitely large table — always returns a full batch of 500
            // The service should stop at MAX_ROWS_PER_RUN = 50_000 (100 batches × 500)
            List<Long> fullBatch = LongStream.rangeClosed(1, 500)
                    .boxed().toList();
            when(outboxEventRepository.findDoneOrFailedIdsOlderThan(any(), anyLong(), anyInt()))
                    .thenReturn(fullBatch);
            when(outboxEventRepository.deleteByIdIn(any())).thenReturn(500);

            int deleted = service.purgeOldOutboxEvents(LocalDateTime.now().minusDays(30));

            assertThat(deleted).isEqualTo(TableRetentionService.MAX_ROWS_PER_RUN);
        }

        @Test
        @DisplayName("emptyTable_returnsZero_doesNotThrow")
        void emptyTable_returnsZero() {
            when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

            TableRetentionService service = new TableRetentionService(
                    outboxEventRepository, idempotencyKeyRepository,
                    transactionManager, new SimpleMeterRegistry());
            service.init();

            when(outboxEventRepository.findDoneOrFailedIdsOlderThan(any(), anyLong(), anyInt()))
                    .thenReturn(List.of());

            int deleted = service.purgeOldOutboxEvents(LocalDateTime.now().minusDays(30));

            assertThat(deleted).isZero();
        }

        @Test
        @DisplayName("idempotencyKeys_largeTable_deletionBoundedByMaxRowsPerRun")
        void idempotencyKeys_largeTable_boundedAtMaxRowsPerRun() {
            when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

            TableRetentionService service = new TableRetentionService(
                    outboxEventRepository, idempotencyKeyRepository,
                    transactionManager, new SimpleMeterRegistry());
            service.init();

            // Simulate full batch of 500 keys returned indefinitely
            List<String> fullBatch = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                fullBatch.add("m1:key" + i);
            }
            when(idempotencyKeyRepository.findExpiredKeysBefore(any(), anyString(), anyInt()))
                    .thenReturn(fullBatch);
            when(idempotencyKeyRepository.deleteByKeyIn(any())).thenReturn(500);

            int deleted = service.purgeExpiredIdempotencyKeys(LocalDateTime.now());

            assertThat(deleted).isEqualTo(TableRetentionService.MAX_ROWS_PER_RUN);
        }
    }
}
