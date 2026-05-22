package com.firstclub.payments.recovery;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link UnknownOutcomeRecoveryMetrics}.
 */
@DisplayName("UnknownOutcomeRecoveryMetrics — Unit Tests")
class UnknownOutcomeRecoveryMetricsTest {

    private SimpleMeterRegistry registry;
    private UnknownOutcomeRecoveryMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new UnknownOutcomeRecoveryMetrics(registry);
        metrics.init();
    }

    @Nested
    @DisplayName("Outcome counters registered on init")
    class RegistrationOnInit {

        @Test
        @DisplayName("SUCCEEDED counter exists after init")
        void init_registersSucceededCounter() {
            Counter c = registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "SUCCEEDED")
                    .counter();
            assertThat(c).isNotNull();
        }

        @Test
        @DisplayName("FAILED counter exists after init")
        void init_registersFailedCounter() {
            Counter c = registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "FAILED")
                    .counter();
            assertThat(c).isNotNull();
        }

        @Test
        @DisplayName("MANUAL_REVIEW counter exists after init")
        void init_registersManualReviewCounter() {
            Counter c = registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "MANUAL_REVIEW")
                    .counter();
            assertThat(c).isNotNull();
        }

        @Test
        @DisplayName("attempt error counter exists after init")
        void init_registersAttemptErrorCounter() {
            Counter c = registry.find(UnknownOutcomeRecoveryMetrics.METRIC_ATTEMPT_ERROR).counter();
            assertThat(c).isNotNull();
        }
    }

    @Nested
    @DisplayName("recordSucceeded")
    class RecordSucceeded {

        @Test
        @DisplayName("increments SUCCEEDED counter")
        void recordSucceeded_incrementsCounter() {
            metrics.recordSucceeded();
            metrics.recordSucceeded();

            double count = registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "SUCCEEDED")
                    .counter().count();
            assertThat(count).isEqualTo(2.0);
        }

        @Test
        @DisplayName("does not increment FAILED or MANUAL_REVIEW")
        void recordSucceeded_doesNotIncrementOthers() {
            metrics.recordSucceeded();

            assertThat(registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "FAILED")
                    .counter().count()).isZero();
            assertThat(registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "MANUAL_REVIEW")
                    .counter().count()).isZero();
        }
    }

    @Nested
    @DisplayName("recordFailed")
    class RecordFailed {

        @Test
        @DisplayName("increments FAILED counter")
        void recordFailed_incrementsCounter() {
            metrics.recordFailed();

            assertThat(registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "FAILED")
                    .counter().count()).isEqualTo(1.0);
        }
    }

    @Nested
    @DisplayName("recordManualReview")
    class RecordManualReview {

        @Test
        @DisplayName("increments MANUAL_REVIEW counter")
        void recordManualReview_incrementsCounter() {
            metrics.recordManualReview();
            metrics.recordManualReview();
            metrics.recordManualReview();

            assertThat(registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "MANUAL_REVIEW")
                    .counter().count()).isEqualTo(3.0);
        }
    }

    @Nested
    @DisplayName("recordAttemptError")
    class RecordAttemptError {

        @Test
        @DisplayName("increments attempt error counter")
        void recordAttemptError_incrementsCounter() {
            metrics.recordAttemptError();
            metrics.recordAttemptError();

            assertThat(registry.find(UnknownOutcomeRecoveryMetrics.METRIC_ATTEMPT_ERROR)
                    .counter().count()).isEqualTo(2.0);
        }

        @Test
        @DisplayName("does not affect resolved counters")
        void recordAttemptError_doesNotAffectResolvedCounters() {
            metrics.recordAttemptError();

            assertThat(registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                    .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, "SUCCEEDED")
                    .counter().count()).isZero();
        }
    }

    @Nested
    @DisplayName("Batch timer")
    class BatchTimer {

        @Test
        @DisplayName("startBatchTimer returns non-null sample")
        void startBatchTimer_returnsNonNull() {
            Timer.Sample sample = metrics.startBatchTimer();
            assertThat(sample).isNotNull();
        }

        @Test
        @DisplayName("stopBatchTimer registers a timer reading")
        void stopBatchTimer_registersTimer() {
            Timer.Sample sample = metrics.startBatchTimer();
            metrics.stopBatchTimer(sample);

            Timer timer = registry.find(UnknownOutcomeRecoveryMetrics.METRIC_BATCH_DURATION).timer();
            assertThat(timer).isNotNull();
            assertThat(timer.count()).isEqualTo(1L);
        }
    }
}
