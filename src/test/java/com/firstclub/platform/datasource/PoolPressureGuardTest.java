package com.firstclub.platform.datasource;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link PoolPressureGuard}.
 *
 * <p>HikariDataSource.getMaximumPoolSize() can be stubbed without a real pool.
 * The guard's active-pct calculation is tested via side effects (isDegraded flag).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("PoolPressureGuard — saturation detection")
class PoolPressureGuardTest {

    @Mock private HikariDataSource schedulerPool;
    @Mock private HikariDataSource outboxPool;

    // ── refresh logic tests ──────────────────────────────────────────────────

    @Nested
    @DisplayName("initial state")
    class InitialState {

        @Test
        @DisplayName("notDegradedByDefault")
        void notDegradedByDefault() {
            stubPoolSize(schedulerPool, 15);
            stubPoolSize(outboxPool, 15);

            PoolPressureGuard guard = buildGuard();
            guard.registerMetrics();

            assertThat(guard.isDegraded()).isFalse();
        }
    }

    @Nested
    @DisplayName("after refresh")
    class AfterRefresh {

        @Test
        @DisplayName("notDegradedWhenHikariMXBeanNull")
        void notDegradedWhenPoolReturnsNullMXBean() {
            stubPoolSize(schedulerPool, 15);
            stubPoolSize(outboxPool, 15);
            // getHikariPoolMXBean returns null by default (Mockito default)
            when(schedulerPool.getHikariPoolMXBean()).thenReturn(null);
            when(outboxPool.getHikariPoolMXBean()).thenReturn(null);

            PoolPressureGuard guard = buildGuard();
            guard.registerMetrics();
            guard.refresh();

            assertThat(guard.isDegraded()).isFalse();
            assertThat(guard.schedulerPressurePct()).isZero();
            assertThat(guard.outboxPressurePct()).isZero();
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private PoolPressureGuard buildGuard() {
        return new PoolPressureGuard(schedulerPool, outboxPool, new SimpleMeterRegistry());
    }

    private static void stubPoolSize(HikariDataSource ds, int size) {
        when(ds.getMaximumPoolSize()).thenReturn(size);
    }
}
