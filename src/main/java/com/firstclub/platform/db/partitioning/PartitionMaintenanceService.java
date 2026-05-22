package com.firstclub.platform.db.partitioning;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Orchestrates partition pre-creation and exposes health state for observation.
 *
 * <p>On startup, ensures that the current month and the next
 * {@link #AHEAD_MONTHS} months have partitions ready for all managed tables.
 * The monthly scheduler calls {@link #ensureUpcomingPartitions()} to keep
 * the lead window rolling without a restart.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PartitionMaintenanceService {

    static final int AHEAD_MONTHS = 2;

    private final PartitionManager partitionManager;
    private final MeterRegistry    meterRegistry;

    private final Map<String, AtomicInteger> partitionCountByTable = new LinkedHashMap<>();

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        log.info("[PARTITION] Startup — ensuring partitions exist for {} tables, {} months ahead",
                PartitionManager.MANAGED_TABLES.size(), AHEAD_MONTHS);
        ensureUpcomingPartitions();
        registerGauges();
        refreshCounts();
    }

    public void ensureUpcomingPartitions() {
        if (!partitionManager.isPostgres()) {
            log.debug("[PARTITION] Skipping — not PostgreSQL");
            return;
        }
        partitionManager.ensureAllManagedPartitions(AHEAD_MONTHS);
        log.info("[PARTITION] Partition pre-creation complete for months 0..{}", AHEAD_MONTHS);
        refreshCounts();
    }

    public Map<String, Integer> partitionCountSnapshot() {
        Map<String, Integer> snapshot = new LinkedHashMap<>();
        partitionCountByTable.forEach((t, ai) -> snapshot.put(t, ai.get()));
        return snapshot;
    }

    // ── internal ────────────────────────────────────────────────────────────────

    private void registerGauges() {
        for (String table : PartitionManager.MANAGED_TABLES) {
            AtomicInteger holder = new AtomicInteger(0);
            partitionCountByTable.put(table, holder);
            meterRegistry.gauge("db.partition.count", List.of(
                    io.micrometer.core.instrument.Tag.of("table", table)), holder, AtomicInteger::get);
        }
    }

    private void refreshCounts() {
        if (!partitionManager.isPostgres()) return;
        for (String table : PartitionManager.MANAGED_TABLES) {
            try {
                int count = partitionManager.getRecordedPartitions(table).size();
                AtomicInteger holder = partitionCountByTable.computeIfAbsent(table, t -> new AtomicInteger(0));
                holder.set(count);
            } catch (Exception e) {
                log.warn("[PARTITION] Could not refresh count for table={}: {}", table, e.getMessage());
            }
        }
    }

    public String nextExpectedPartitionName(String table) {
        return partitionManager.resolvePartitionName(table, YearMonth.now().plusMonths(1));
    }
}
