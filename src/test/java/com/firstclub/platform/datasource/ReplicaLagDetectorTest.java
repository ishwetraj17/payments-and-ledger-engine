package com.firstclub.platform.datasource;

import com.firstclub.platform.datasource.topology.TopologyEventRecorder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ReplicaLagDetector — lag monitoring and fallback")
class ReplicaLagDetectorTest {

    @Mock private JdbcTemplate                      jdbcTemplate;
    @Mock private DataSource                        dataSource;
    @Mock private ObjectProvider<TopologyEventRecorder> topologyProvider;

    private SimpleMeterRegistry registry;
    private ReplicaLagDetector  detector;

    private static final String REPLAY_LAG_QUERY =
            "SELECT COALESCE(EXTRACT(EPOCH FROM MAX(replay_lag))::BIGINT, 0) " +
            "FROM pg_stat_replication";

    private static final String WRITE_LAG_QUERY =
            "SELECT COALESCE(EXTRACT(EPOCH FROM MAX(write_lag))::BIGINT, 0) " +
            "FROM pg_stat_replication";

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        detector = new ReplicaLagDetector(jdbcTemplate, dataSource, registry, topologyProvider);
        detector.registerMetrics();
        // Default: no topology recorder available
        when(topologyProvider.getIfAvailable()).thenReturn(null);
    }

    @Nested
    @DisplayName("Metrics registration")
    class MetricsRegistration {

        @Test
        @DisplayName("replayLagGaugeRegistered")
        void replayLagGaugeRegistered() {
            assertThat(registry.find("db.replica.replay_lag.seconds").gauge()).isNotNull();
        }

        @Test
        @DisplayName("writeLagGaugeRegistered")
        void writeLagGaugeRegistered() {
            assertThat(registry.find("db.replica.write_lag.seconds").gauge()).isNotNull();
        }

        @Test
        @DisplayName("legacyLagGaugeRegistered")
        void lagGaugeRegistered() {
            assertThat(registry.find("db.replica.lag.seconds").gauge()).isNotNull();
        }

        @Test
        @DisplayName("safeGaugeRegistered")
        void safeGaugeRegistered() {
            assertThat(registry.find("db.replica.safe").gauge()).isNotNull();
        }
    }

    @Nested
    @DisplayName("checkLag — routing decisions use replay_lag")
    class CheckLag {

        @Test
        @DisplayName("lowReplayLag_replicaSafe")
        void lowLag_replicaSafe() {
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(5L);
            when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(3L);

            detector.checkLag();

            assertThat(detector.currentLagSeconds()).isEqualTo(5L);
            assertThat(detector.currentReplayLagSeconds()).isEqualTo(5L);
            assertThat(detector.isReplicaSafe()).isTrue();
        }

        @Test
        @DisplayName("lagAboveThreshold_replicaUnsafe")
        void highLag_replicaUnsafe() {
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(60L);
            when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(55L);

            detector.checkLag();

            assertThat(detector.currentLagSeconds()).isEqualTo(60L);
            assertThat(detector.isReplicaSafe()).isFalse();
        }

        @Test
        @DisplayName("jdbcException_doesNotThrow")
        void jdbcFailure_swallowed() {
            when(jdbcTemplate.queryForObject(anyString(), eq(Long.class)))
                    .thenThrow(new RuntimeException("connection refused"));

            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> detector.checkLag());
        }

        @Test
        @DisplayName("nullLagResult_treatedAsZero")
        void nullResult_treatedAsZero() {
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(null);
            when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(null);

            detector.checkLag();

            assertThat(detector.currentLagSeconds()).isZero();
            assertThat(detector.isReplicaSafe()).isTrue();
        }
    }

    @Nested
    @DisplayName("testReplayLagAboveThreshold_disablesReplica")
    class ReplayLagRoutingDecisions {

        @Test
        @DisplayName("testReplayLagAboveThreshold_disablesReplica")
        void testReplayLagAboveThreshold_disablesReplica() {
            // replay_lag (45s) > default threshold (30s) → replica disabled
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(45L);
            when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(20L);

            detector.checkLag();

            assertThat(detector.isReplicaSafe()).isFalse();
            assertThat(detector.currentReplayLagSeconds()).isEqualTo(45L);
        }

        @Test
        @DisplayName("testReplayLagBelowThreshold_enablesReplicaAfterHysteresis")
        void testReplayLagBelowThreshold_enablesReplica() {
            // First: set unsafe state
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(45L);
            when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(20L);
            detector.checkLag();
            assertThat(detector.isReplicaSafe()).isFalse();

            // Hysteresis: require recoveryCycles (default=3) consecutive safe readings before restoring
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(10L);
            when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(5L);
            detector.checkLag(); // safe reading 1 — still not restored
            assertThat(detector.isReplicaSafe()).isFalse();
            detector.checkLag(); // safe reading 2 — still not restored
            assertThat(detector.isReplicaSafe()).isFalse();
            detector.checkLag(); // safe reading 3 — now restored (>= recoveryCycles)
            assertThat(detector.isReplicaSafe()).isTrue();
            assertThat(detector.currentReplayLagSeconds()).isEqualTo(10L);
        }

        @Test
        @DisplayName("testUnsafeReadingResetsHysteresisCounter")
        void testUnsafeReadingResetsHysteresisCounter() {
            // First: set unsafe state
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(45L);
            when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(20L);
            detector.checkLag();
            assertThat(detector.isReplicaSafe()).isFalse();

            // Two safe readings...
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(10L);
            detector.checkLag();
            detector.checkLag();
            assertThat(detector.isReplicaSafe()).isFalse(); // still not restored

            // One unsafe reading resets the counter
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(45L);
            detector.checkLag();
            assertThat(detector.isReplicaSafe()).isFalse(); // still unsafe

            // Need 3 more consecutive safe readings from scratch
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(10L);
            detector.checkLag();
            detector.checkLag();
            assertThat(detector.isReplicaSafe()).isFalse(); // 2 safe — not yet
            detector.checkLag();
            assertThat(detector.isReplicaSafe()).isTrue(); // 3 safe — restored
        }

        @Test
        @DisplayName("testWriteLagMetricStillRecorded")
        void testWriteLagMetricStillRecorded() {
            when(jdbcTemplate.queryForObject(eq(REPLAY_LAG_QUERY), eq(Long.class))).thenReturn(5L);
            when(jdbcTemplate.queryForObject(eq(WRITE_LAG_QUERY),  eq(Long.class))).thenReturn(12L);

            detector.checkLag();

            // write_lag metric must be recorded even though it doesn't affect routing
            assertThat(detector.currentWriteLagSeconds()).isEqualTo(12L);
            assertThat(registry.find("db.replica.write_lag.seconds").gauge()).isNotNull();
            assertThat(registry.find("db.replica.write_lag.seconds").gauge().value()).isEqualTo(12.0);
        }
    }
}
