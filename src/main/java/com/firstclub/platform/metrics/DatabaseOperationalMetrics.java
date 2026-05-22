package com.firstclub.platform.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Micrometer gauges backed by lightweight PostgreSQL system-catalog queries.
 *
 * <h3>Published metrics</h3>
 * <pre>
 *   db.table.size.bytes{table="outbox_events"}      — heap + toast + index bytes
 *   db.table.size.bytes{table="idempotency_keys"}
 *   db.table.size.bytes{table="domain_events"}
 *   db.table.size.bytes{table="payment_attempts"}
 *   db.table.size.bytes{table="audit_entries"}
 *   db.lock.wait.sessions                           — pg_stat_activity rows blocked on Lock
 *   db.outbox.oldest.event.age.seconds              — age of oldest NEW outbox event
 *   db.idempotency.expired.count                    — expired-but-not-yet-cleaned-up keys
 * </pre>
 *
 * <h3>Query cost</h3>
 * All queries use {@code pg_relation_size} or {@code pg_stat_activity} — both
 * are O(1) catalog reads, safe to run on every Prometheus scrape (every 15 s).
 * The {@code refreshSnapshots()} method is called on a schedule rather than
 * inline in gauge suppliers, preventing gauge supplier threads from blocking
 * on slow queries.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DatabaseOperationalMetrics {

    private final JdbcTemplate  jdbcTemplate;
    private final MeterRegistry meterRegistry;

    // Snapshot holders — updated by refreshSnapshots(), read by Prometheus gauges
    private final AtomicLong outboxEventsSizeBytes      = new AtomicLong(0);
    private final AtomicLong idempotencyKeysSizeBytes   = new AtomicLong(0);
    private final AtomicLong domainEventsSizeBytes      = new AtomicLong(0);
    private final AtomicLong paymentAttemptsSizeBytes   = new AtomicLong(0);
    private final AtomicLong auditEntriesSizeBytes      = new AtomicLong(0);
    private final AtomicLong lockWaitSessions           = new AtomicLong(0);
    private final AtomicLong outboxOldestEventAgeSeconds= new AtomicLong(0);
    private final AtomicLong idempotencyExpiredCount    = new AtomicLong(0);

    @PostConstruct
    public void registerGauges() {
        Gauge.builder("db.table.size.bytes", outboxEventsSizeBytes, AtomicLong::get)
                .description("Total size (heap+toast+index) of outbox_events table in bytes")
                .tag("table", "outbox_events")
                .register(meterRegistry);

        Gauge.builder("db.table.size.bytes", idempotencyKeysSizeBytes, AtomicLong::get)
                .description("Total size of idempotency_keys table in bytes")
                .tag("table", "idempotency_keys")
                .register(meterRegistry);

        Gauge.builder("db.table.size.bytes", domainEventsSizeBytes, AtomicLong::get)
                .description("Total size of domain_events table in bytes")
                .tag("table", "domain_events")
                .register(meterRegistry);

        Gauge.builder("db.table.size.bytes", paymentAttemptsSizeBytes, AtomicLong::get)
                .description("Total size of payment_attempts table in bytes")
                .tag("table", "payment_attempts")
                .register(meterRegistry);

        Gauge.builder("db.table.size.bytes", auditEntriesSizeBytes, AtomicLong::get)
                .description("Total size of audit_entries table in bytes")
                .tag("table", "audit_entries")
                .register(meterRegistry);

        Gauge.builder("db.lock.wait.sessions", lockWaitSessions, AtomicLong::get)
                .description("Number of pg_stat_activity sessions currently blocked waiting for a Lock")
                .register(meterRegistry);

        Gauge.builder("db.outbox.oldest.event.age.seconds", outboxOldestEventAgeSeconds, AtomicLong::get)
                .description("Age in seconds of the oldest NEW outbox event; 0 when queue is empty")
                .register(meterRegistry);

        Gauge.builder("db.idempotency.expired.count", idempotencyExpiredCount, AtomicLong::get)
                .description("Number of idempotency_keys rows past their expires_at TTL awaiting cleanup")
                .register(meterRegistry);
    }

    /**
     * Refreshes all snapshot values. Should be called on a fixed schedule
     * (e.g. every 60 seconds) so gauge reads are never blocking.
     */
    public void refreshSnapshots() {
        refreshTableSize("outbox_events",    outboxEventsSizeBytes);
        refreshTableSize("idempotency_keys", idempotencyKeysSizeBytes);
        refreshTableSize("domain_events",    domainEventsSizeBytes);
        refreshTableSize("payment_attempts", paymentAttemptsSizeBytes);
        refreshTableSize("audit_entries",    auditEntriesSizeBytes);
        refreshLockWaits();
        refreshOutboxOldestAge();
        refreshIdempotencyExpiredCount();
    }

    private void refreshTableSize(String tableName, AtomicLong holder) {
        try {
            Long bytes = jdbcTemplate.queryForObject(
                    "SELECT pg_total_relation_size(?)", Long.class, tableName);
            holder.set(bytes != null ? bytes : 0L);
        } catch (Exception e) {
            log.debug("db.table.size refresh failed for {}: {}", tableName, e.getMessage());
        }
    }

    private void refreshLockWaits() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'",
                    Integer.class);
            lockWaitSessions.set(count != null ? count : 0L);
        } catch (Exception e) {
            log.debug("db.lock.wait refresh failed: {}", e.getMessage());
        }
    }

    private void refreshOutboxOldestAge() {
        try {
            Long ageSeconds = jdbcTemplate.queryForObject(
                    "SELECT EXTRACT(EPOCH FROM (NOW() - MIN(created_at)))::BIGINT " +
                    "FROM outbox_events WHERE status = 'NEW'",
                    Long.class);
            outboxOldestEventAgeSeconds.set(ageSeconds != null ? ageSeconds : 0L);
        } catch (Exception e) {
            log.debug("db.outbox.oldest refresh failed: {}", e.getMessage());
        }
    }

    private void refreshIdempotencyExpiredCount() {
        try {
            Long count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM idempotency_keys WHERE expires_at < NOW()",
                    Long.class);
            idempotencyExpiredCount.set(count != null ? count : 0L);
        } catch (Exception e) {
            log.debug("db.idempotency.expired refresh failed: {}", e.getMessage());
        }
    }
}
