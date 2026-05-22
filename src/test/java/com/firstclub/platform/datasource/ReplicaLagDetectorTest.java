package com.firstclub.platform.datasource;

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
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ReplicaLagDetector — lag monitoring and fallback")
class ReplicaLagDetectorTest {

    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private DataSource   dataSource;

    private SimpleMeterRegistry registry;
    private ReplicaLagDetector  detector;

    private static final String LAG_QUERY =
            "SELECT COALESCE(EXTRACT(EPOCH FROM MAX(write_lag))::BIGINT, 0) " +
            "FROM pg_stat_replication";

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        detector = new ReplicaLagDetector(jdbcTemplate, dataSource, registry);
        detector.registerMetrics();
    }

    @Nested
    @DisplayName("Metrics registration")
    class MetricsRegistration {

        @Test
        @DisplayName("lagGaugeRegistered")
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
    @DisplayName("checkLag")
    class CheckLag {

        @Test
        @DisplayName("lowLag_replicaSafe")
        void lowLag_replicaSafe() {
            when(jdbcTemplate.queryForObject(eq(LAG_QUERY), eq(Long.class))).thenReturn(5L);

            detector.checkLag();

            assertThat(detector.currentLagSeconds()).isEqualTo(5L);
            assertThat(detector.isReplicaSafe()).isTrue();
        }

        @Test
        @DisplayName("lagAboveThreshold_replicaUnsafe")
        void highLag_replicaUnsafe() {
            when(jdbcTemplate.queryForObject(eq(LAG_QUERY), eq(Long.class))).thenReturn(60L);

            detector.checkLag();

            assertThat(detector.currentLagSeconds()).isEqualTo(60L);
            assertThat(detector.isReplicaSafe()).isFalse();
        }

        @Test
        @DisplayName("jdbcException_doesNotThrow")
        void jdbcFailure_swallowed() {
            when(jdbcTemplate.queryForObject(eq(LAG_QUERY), eq(Long.class)))
                    .thenThrow(new RuntimeException("connection refused"));

            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> detector.checkLag());
        }

        @Test
        @DisplayName("nullLagResult_treatedAsZero")
        void nullResult_treatedAsZero() {
            when(jdbcTemplate.queryForObject(eq(LAG_QUERY), eq(Long.class))).thenReturn(null);

            detector.checkLag();

            assertThat(detector.currentLagSeconds()).isZero();
            assertThat(detector.isReplicaSafe()).isTrue();
        }
    }
}
