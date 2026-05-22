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
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Phase 4 tests for {@link DatabaseOperationalMetrics}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DatabaseOperationalMetrics — operational gauges")
class DatabaseOperationalMetricsTest {

    @Mock private JdbcTemplate jdbcTemplate;

    private MeterRegistry       registry;
    private DatabaseOperationalMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics  = new DatabaseOperationalMetrics(jdbcTemplate, registry);
        metrics.registerGauges();
    }

    @Nested
    @DisplayName("Gauge registration")
    class GaugeRegistration {

        @Test
        @DisplayName("allExpectedGaugesRegistered")
        void allGaugesAreRegistered() {
            // Table size gauges
            assertThat(findGauge("db.table.size.bytes", "table", "outbox_events")).isNotNull();
            assertThat(findGauge("db.table.size.bytes", "table", "idempotency_keys")).isNotNull();
            assertThat(findGauge("db.table.size.bytes", "table", "domain_events")).isNotNull();
            assertThat(findGauge("db.table.size.bytes", "table", "payment_attempts")).isNotNull();
            assertThat(findGauge("db.table.size.bytes", "table", "audit_entries")).isNotNull();
            // Operational gauges
            assertThat(registry.find("db.lock.wait.sessions").gauge()).isNotNull();
            assertThat(registry.find("db.outbox.oldest.event.age.seconds").gauge()).isNotNull();
            assertThat(registry.find("db.idempotency.expired.count").gauge()).isNotNull();
        }
    }

    @Nested
    @DisplayName("Snapshot refresh")
    class SnapshotRefresh {

        @Test
        @DisplayName("refreshSnapshots_propagatesTableSizeToGauge")
        void refreshSnapshots_tableSizeUpdated() {
            // Stub ALL pg_total_relation_size calls to 0 first, then specific one to a known value.
            // In Mockito, the MOST SPECIFIC stub registered last for the same args wins.
            when(jdbcTemplate.queryForObject(
                    eq("SELECT pg_total_relation_size(?)"), eq(Long.class), any()))
                    .thenReturn(0L);
            when(jdbcTemplate.queryForObject(
                    eq("SELECT pg_total_relation_size(?)"), eq(Long.class), eq("outbox_events")))
                    .thenReturn(12_345_678L);
            stubZeroForLockWaits();
            stubZeroForOldestAge();
            stubZeroForExpiredCount();

            metrics.refreshSnapshots();

            Gauge g = findGauge("db.table.size.bytes", "table", "outbox_events");
            assertThat(g).isNotNull();
            assertThat(g.value()).isEqualTo(12_345_678.0);
        }

        @Test
        @DisplayName("refreshSnapshots_lockWaitCountUpdated")
        void refreshSnapshots_lockWaitsUpdated() {
            stubZeroForTableSizeQueries();
            when(jdbcTemplate.queryForObject(
                    eq("SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'"),
                    eq(Integer.class)))
                    .thenReturn(3);
            stubZeroForOldestAge();
            stubZeroForExpiredCount();

            metrics.refreshSnapshots();

            assertThat(registry.find("db.lock.wait.sessions").gauge().value()).isEqualTo(3.0);
        }

        @Test
        @DisplayName("jdbcExceptionDuringRefresh_doesNotThrow")
        void refreshSnapshots_jdbcFailure_swallowsException() {
            when(jdbcTemplate.queryForObject(any(String.class), eq(Long.class), any()))
                    .thenThrow(new RuntimeException("connection refused"));
            when(jdbcTemplate.queryForObject(any(String.class), eq(Integer.class)))
                    .thenThrow(new RuntimeException("connection refused"));

            // Must not throw — metric refresh failure must never bring down the app
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                    () -> metrics.refreshSnapshots());
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private Gauge findGauge(String name, String tagKey, String tagValue) {
        return registry.find(name).tag(tagKey, tagValue).gauge();
    }

    private void stubZeroForTableSizeQueries() {
        when(jdbcTemplate.queryForObject(
                eq("SELECT pg_total_relation_size(?)"), eq(Long.class), any()))
                .thenReturn(0L);
    }

    private void stubZeroForLockWaits() {
        when(jdbcTemplate.queryForObject(
                eq("SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'"),
                eq(Integer.class)))
                .thenReturn(0);
    }

    private void stubZeroForOldestAge() {
        when(jdbcTemplate.queryForObject(
                eq("SELECT EXTRACT(EPOCH FROM (NOW() - MIN(created_at)))::BIGINT " +
                   "FROM outbox_events WHERE status = 'NEW'"),
                eq(Long.class)))
                .thenReturn(0L);
    }

    private void stubZeroForExpiredCount() {
        when(jdbcTemplate.queryForObject(
                eq("SELECT COUNT(*) FROM idempotency_keys WHERE expires_at < NOW()"),
                eq(Long.class)))
                .thenReturn(0L);
    }
}
