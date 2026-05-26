package com.firstclub.platform.chaos;

import com.firstclub.platform.datasource.ReplicaLagDetector;
import com.firstclub.platform.datasource.topology.TopologyEventRecorder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit-level chaos tests for replica lag detection scenarios.
 *
 * <p>Simulates fault conditions using mocks — no real database or network required.
 * Verifies that:
 * <ul>
 *   <li>The replica routing flag is disabled when replay_lag exceeds the threshold.</li>
 *   <li>The replica routing flag is re-enabled after lag recovery.</li>
 *   <li>A query failure does not change the routing state (safe default: preserve current).</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ReplicaLagChaosTest — lag fault simulation")
class ReplicaLagChaosTest {

    private static final String REPLAY_LAG_QUERY =
            "SELECT COALESCE(EXTRACT(EPOCH FROM MAX(replay_lag))::BIGINT, 0) FROM pg_stat_replication";
    private static final String WRITE_LAG_QUERY =
            "SELECT COALESCE(EXTRACT(EPOCH FROM MAX(write_lag))::BIGINT, 0) FROM pg_stat_replication";

    @Mock private JdbcTemplate                         jdbcTemplate;
    @Mock private DataSource                            dataSource;
    @Mock private ObjectProvider<TopologyEventRecorder> topologyProvider;

    private SimpleMeterRegistry registry;
    private ReplicaLagDetector  detector;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        // Use plain DataSource mock (not PoolSegmentedDataSource) — tests routing via isReplicaSafe()
        detector = new ReplicaLagDetector(jdbcTemplate, dataSource, registry, topologyProvider);
        // Invoke registerMetrics via reflection to avoid package-private visibility
        try {
            var m = ReplicaLagDetector.class.getDeclaredMethod("registerMetrics");
            m.setAccessible(true);
            m.invoke(detector);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        when(topologyProvider.getIfAvailable()).thenReturn(null);
    }

    @Test
    @DisplayName("simulateLagExceedsThreshold_disablesReplica")
    void simulateLagExceedsThreshold_disablesReplica() {
        // replay_lag (45s) > default threshold (30s) → isReplicaSafe() must return false
        when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(45L);
        when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(20L);

        detector.checkLag();

        assertThat(detector.isReplicaSafe()).isFalse();
        assertThat(detector.currentReplayLagSeconds()).isEqualTo(45L);
    }

    @Test
    @DisplayName("simulateLagRecovery_reEnablesReplica")
    void simulateLagRecovery_reEnablesReplica() {
        // Step 1: push lag above threshold
        when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(45L);
        when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(20L);
        detector.checkLag();
        assertThat(detector.isReplicaSafe()).isFalse();

        // Step 2: lag drops below threshold — hysteresis requires 3 consecutive safe readings
        when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(5L);
        when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(3L);
        detector.checkLag();
        assertThat(detector.isReplicaSafe()).isFalse(); // still unsafe — only 1/3 safe readings
        detector.checkLag();
        assertThat(detector.isReplicaSafe()).isFalse(); // still unsafe — only 2/3 safe readings
        detector.checkLag();

        assertThat(detector.isReplicaSafe()).isTrue();
        assertThat(detector.currentReplayLagSeconds()).isEqualTo(5L);
    }

    @Test
    @DisplayName("simulatePrimaryQueryFailure_doesNotChangeState")
    void simulatePrimaryQueryFailure_doesNotChangeState() {
        // Baseline: replica is healthy
        when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(5L);
        when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(3L);
        detector.checkLag();
        boolean safeBeforeFailure = detector.isReplicaSafe();

        // Chaos: ALL queries throw connection refused
        when(jdbcTemplate.queryForObject(anyString(), eq(Long.class)))
                .thenThrow(new DataAccessException("connection refused") {});

        // Must not throw, and routing state must be preserved
        assertDoesNotThrow(() -> detector.checkLag());
        assertThat(detector.isReplicaSafe()).isEqualTo(safeBeforeFailure);
    }

    @Test
    @DisplayName("simulateLagAtExactThreshold_replicaStillSafe")
    void simulateLagAtExactThreshold_replicaStillSafe() {
        // Lag exactly at threshold (30s) → should be safe (<=, not <)
        when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(30L);
        when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(25L);

        detector.checkLag();

        assertThat(detector.isReplicaSafe()).isTrue();
    }

    @Test
    @DisplayName("writeLagFailure_doesNotBlockReplayLagDecision")
    void writeLagFailure_doesNotBlockReplayLagDecision() {
        // replay_lag succeeds; write_lag query fails — routing decision must still be made
        when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(10L);
        when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class)))
                .thenThrow(new DataAccessException("write_lag unavailable") {});

        assertDoesNotThrow(() -> detector.checkLag());
        assertThat(detector.isReplicaSafe()).isTrue();
        assertThat(detector.currentReplayLagSeconds()).isEqualTo(10L);
    }
}
