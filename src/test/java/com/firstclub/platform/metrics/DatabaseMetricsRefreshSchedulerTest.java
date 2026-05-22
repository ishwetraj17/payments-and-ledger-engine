package com.firstclub.platform.metrics;

import com.firstclub.platform.datasource.PoolPressureGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class DatabaseMetricsRefreshSchedulerTest {

    @Mock DatabaseOperationalMetrics dbMetrics;
    @Mock PoolPressureGuard          poolPressureGuard;
    @Mock JvmPressureMetrics         jvmPressureMetrics;

    @InjectMocks DatabaseMetricsRefreshScheduler scheduler;

    @Test
    void refresh_invokesAllDelegates() {
        scheduler.refresh();

        verify(dbMetrics).refreshSnapshots();
        verify(poolPressureGuard).refresh();
        verify(jvmPressureMetrics).refresh();
    }

    @Test
    void refresh_callsInCorrectOrder() {
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(
                dbMetrics, poolPressureGuard, jvmPressureMetrics);

        scheduler.refresh();

        order.verify(dbMetrics).refreshSnapshots();
        order.verify(poolPressureGuard).refresh();
        order.verify(jvmPressureMetrics).refresh();
    }
}
