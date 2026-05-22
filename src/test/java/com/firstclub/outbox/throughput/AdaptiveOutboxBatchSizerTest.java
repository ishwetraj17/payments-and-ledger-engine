package com.firstclub.outbox.throughput;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdaptiveOutboxBatchSizer — batch size adaptation")
class AdaptiveOutboxBatchSizerTest {

    @Mock private OutboxEventRepository outboxEventRepository;

    private AdaptiveOutboxBatchSizer sizer;

    @BeforeEach
    void setUp() {
        sizer = new AdaptiveOutboxBatchSizer(outboxEventRepository, new SimpleMeterRegistry());
        sizer.registerMetrics();
    }

    @Nested
    @DisplayName("Default state")
    class DefaultState {

        @Test
        @DisplayName("initialBatchSize_isDefault")
        void initialBatchIsDefault() {
            assertThat(sizer.currentBatch()).isEqualTo(AdaptiveOutboxBatchSizer.DEFAULT_BATCH);
        }
    }

    @Nested
    @DisplayName("Scale-up on high backlog")
    class ScaleUp {

        @Test
        @DisplayName("backlogAboveHighWater_increasesBatch")
        void recordPollResult_highBacklog_increasesBatch() {
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(400L);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(200L);
            // backlog = 600 > HIGH_WATER_MARK=500

            int before = sizer.currentBatch();
            sizer.recordPollResult(before); // full batch returned

            assertThat(sizer.currentBatch()).isEqualTo(before + AdaptiveOutboxBatchSizer.STEP_SIZE);
        }

        @Test
        @DisplayName("batchNeverExceedsMax")
        void batchNeverExceedsMax() {
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(9999L);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(0L);

            // Drive the sizer to MAX by repeated scale-up calls
            for (int i = 0; i < 100; i++) {
                sizer.recordPollResult(sizer.currentBatch());
            }
            assertThat(sizer.currentBatch()).isEqualTo(AdaptiveOutboxBatchSizer.MAX_BATCH);
        }
    }

    @Nested
    @DisplayName("Scale-down on queue drain")
    class ScaleDown {

        @Test
        @DisplayName("partialPoll_decreasesBatch")
        void recordPollResult_partialBatch_decreasesBatch() {
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(0L);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(0L);
            // backlog = 0 < HIGH_WATER_MARK

            int before = sizer.currentBatch();
            sizer.recordPollResult(before - 5); // returned fewer than batch size

            assertThat(sizer.currentBatch()).isEqualTo(before - AdaptiveOutboxBatchSizer.STEP_SIZE);
        }

        @Test
        @DisplayName("batchNeverGoesBelowMin")
        void batchNeverGoesBelowMin() {
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(0L);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(0L);

            for (int i = 0; i < 100; i++) {
                sizer.recordPollResult(0);
            }
            assertThat(sizer.currentBatch()).isEqualTo(AdaptiveOutboxBatchSizer.MIN_BATCH);
        }
    }

    @Nested
    @DisplayName("Stable state")
    class StableState {

        @Test
        @DisplayName("backlogBelowHighWater_fullBatch_noChange")
        void recordPollResult_belowHighWaterFullBatch_noChange() {
            when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(10L);
            when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(0L);
            // backlog = 10 < 500, but full batch returned

            int before = sizer.currentBatch();
            sizer.recordPollResult(before);

            assertThat(sizer.currentBatch()).isEqualTo(before);
        }
    }
}
