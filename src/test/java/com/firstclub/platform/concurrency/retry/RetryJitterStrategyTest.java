package com.firstclub.platform.concurrency.retry;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RetryJitterStrategyTest {

    private final RetryJitterStrategy strategy = new RetryJitterStrategy();

    @Test
    void addJitter_zeroBase_returnsZero() {
        assertThat(strategy.addJitter(0, 0.5)).isEqualTo(0L);
    }

    @Test
    void addJitter_negativeBase_returnsZero() {
        assertThat(strategy.addJitter(-100, 0.5)).isEqualTo(0L);
    }

    @Test
    void addJitter_zeroFraction_returnsBaseExactly() {
        assertThat(strategy.addJitter(1000, 0.0)).isEqualTo(1000L);
    }

    @Test
    void addJitter_negativeFraction_returnsBaseExactly() {
        assertThat(strategy.addJitter(1000, -0.5)).isEqualTo(1000L);
    }

    @RepeatedTest(50)
    void addJitter_fullFraction_resultBetweenBaseAndTwiceBase() {
        long result = strategy.addJitter(1000, 1.0);
        assertThat(result).isGreaterThanOrEqualTo(1000L).isLessThan(2000L);
    }

    @RepeatedTest(50)
    void addJitter_halfFraction_resultBetweenBaseAndOnePointFiveBase() {
        long result = strategy.addJitter(1000, 0.5);
        assertThat(result).isGreaterThanOrEqualTo(1000L).isLessThan(1501L);
    }

    @RepeatedTest(50)
    void addJitter_fractionExceedsOne_clampedToOne() {
        long result = strategy.addJitter(1000, 5.0);
        // fraction clamped to 1.0 → result in [1000, 2000)
        assertThat(result).isGreaterThanOrEqualTo(1000L).isLessThan(2000L);
    }

    @RepeatedTest(50)
    void addJitter_alwaysAtLeastBaseDelay() {
        long result = strategy.addJitter(500, 0.3);
        assertThat(result).isGreaterThanOrEqualTo(500L);
    }

    @Test
    void addJitter_zeroBothArgs_returnsZero() {
        assertThat(strategy.addJitter(0, 0.0)).isEqualTo(0L);
    }
}
