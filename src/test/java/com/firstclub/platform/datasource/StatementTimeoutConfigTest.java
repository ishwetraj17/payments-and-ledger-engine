package com.firstclub.platform.datasource;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that per-pool statement and lock timeout defaults are configured correctly
 * in PoolProperties defaults, and that PoolConfig stores them properly.
 */
class StatementTimeoutConfigTest {

    @Test
    void apiPool_hasShortStatementTimeout() {
        PoolProperties props = new PoolProperties();
        assertThat(props.getApi().getStatementTimeoutMs()).isEqualTo(5_000L);
        assertThat(props.getApi().getLockTimeoutMs()).isEqualTo(2_000L);
    }

    @Test
    void schedulerPool_hasLongStatementTimeout() {
        PoolProperties props = new PoolProperties();
        assertThat(props.getScheduler().getStatementTimeoutMs()).isEqualTo(120_000L);
        assertThat(props.getScheduler().getLockTimeoutMs()).isEqualTo(5_000L);
    }

    @Test
    void outboxPool_hasMediumStatementTimeout() {
        PoolProperties props = new PoolProperties();
        assertThat(props.getOutbox().getStatementTimeoutMs()).isEqualTo(10_000L);
        assertThat(props.getOutbox().getLockTimeoutMs()).isEqualTo(3_000L);
    }

    @Test
    void reconciliationPool_hasLongestStatementTimeout() {
        PoolProperties props = new PoolProperties();
        assertThat(props.getReconciliation().getStatementTimeoutMs()).isEqualTo(300_000L);
        assertThat(props.getReconciliation().getLockTimeoutMs()).isEqualTo(10_000L);
    }

    @Test
    void poolConfig_zeroTimeouts_noInitSqlGenerated() {
        PoolProperties.PoolConfig cfg = new PoolProperties.PoolConfig(
                5, 1, 5_000, 30_000, 60_000, 1_800_000, "test-pool");
        assertThat(cfg.getStatementTimeoutMs()).isZero();
        assertThat(cfg.getLockTimeoutMs()).isZero();
    }

    @Test
    void poolConfig_fullConstructor_storesTimeouts() {
        PoolProperties.PoolConfig cfg = new PoolProperties.PoolConfig(
                5, 1, 5_000, 30_000, 60_000, 1_800_000, "test-pool", 8_000L, 1_500L);
        assertThat(cfg.getStatementTimeoutMs()).isEqualTo(8_000L);
        assertThat(cfg.getLockTimeoutMs()).isEqualTo(1_500L);
    }
}
