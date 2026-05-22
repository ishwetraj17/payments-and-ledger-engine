package com.firstclub.platform.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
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

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("VacuumBloatMetrics — pg_stat_user_tables gauges")
class VacuumBloatMetricsTest {

    @Mock private JdbcTemplate jdbcTemplate;

    private MeterRegistry    registry;
    private VacuumBloatMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics  = new VacuumBloatMetrics(jdbcTemplate, registry);
        metrics.registerGauges();
    }

    @Nested
    @DisplayName("Gauge registration")
    class GaugeRegistration {

        @Test
        @DisplayName("allGaugesRegisteredForManagedTables")
        void allGaugesRegistered() {
            assertThat(registry.find("db.dead.tup.count").tag("table", "outbox_events").gauge()).isNotNull();
            assertThat(registry.find("db.last.autovacuum.seconds.ago").tag("table", "idempotency_keys").gauge()).isNotNull();
            assertThat(registry.find("db.bloat.ratio.pct").tag("table", "payment_attempts").gauge()).isNotNull();
        }
    }

    @Nested
    @DisplayName("Snapshot refresh")
    class SnapshotRefresh {

        @Test
        @DisplayName("deadTupCountUpdatedFromQuery")
        void deadTupCountUpdated() {
            when(jdbcTemplate.queryForMap(anyString(), any(Object[].class)))
                    .thenReturn(Map.of("n_dead_tup", 12_000L, "n_live_tup", 500_000L, "vacuum_lag", 600L));

            metrics.refresh();

            Gauge g = registry.find("db.dead.tup.count").tag("table", "outbox_events").gauge();
            assertThat(g).isNotNull();
            assertThat(g.value()).isEqualTo(12_000.0);
        }

        @Test
        @DisplayName("jdbcException_doesNotThrow")
        void jdbcFailure_swallowed() {
            when(jdbcTemplate.queryForMap(anyString(), any(Object[].class)))
                    .thenThrow(new RuntimeException("connection lost"));

            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> metrics.refresh());
        }
    }
}
