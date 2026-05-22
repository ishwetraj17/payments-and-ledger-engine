package com.firstclub.platform.datasource.topology;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records topology change events to the {@code topology_events} table.
 *
 * <p>This service is called by {@link com.firstclub.platform.datasource.ReplicaLagDetector}
 * on replica state transitions (lag exceeded → fallback; lag recovered → re-enable).
 * It can also be called by any component that detects a topology change (e.g. a
 * primary failover monitor, a PgBouncer health-check listener).
 *
 * <p>Uses {@link Propagation#REQUIRES_NEW} so that topology event recording never
 * participates in — or rolls back — the caller's business transaction.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TopologyEventRecorder {

    private final TopologyEventLogRepository repository;
    private final DatabaseTopologyProvider   topologyProvider;

    /**
     * Records a topology event with the current primary/replica URLs and an
     * optional notes string derived from the supplied lag value.
     *
     * @param eventType  the type of topology change
     * @param lagSeconds current replication lag in seconds (used as notes context)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(TopologyEventType eventType, long lagSeconds) {
        String primaryUrl = safeGet(topologyProvider::primaryUrl);
        String replicaUrl = topologyProvider.replicaUrl().orElse(null);
        String notes = "replay_lag=" + lagSeconds + "s";

        TopologyEventLog event = TopologyEventLog.builder()
                .eventType(eventType.name())
                .primaryUrl(primaryUrl)
                .replicaUrl(replicaUrl)
                .notes(notes)
                .acknowledged(false)
                .build();

        repository.save(event);
        log.info("[TOPOLOGY] Recorded {} event: primaryUrl={} replicaUrl={} notes={}",
                eventType, primaryUrl, replicaUrl, notes);
    }

    /**
     * Records a topology event without a lag context (e.g. REPLICA_ADDED, PRIMARY_FAILOVER).
     *
     * @param eventType the type of topology change
     * @param notes     free-text context for the operator
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(TopologyEventType eventType, String notes) {
        String primaryUrl = safeGet(topologyProvider::primaryUrl);
        String replicaUrl = topologyProvider.replicaUrl().orElse(null);

        TopologyEventLog event = TopologyEventLog.builder()
                .eventType(eventType.name())
                .primaryUrl(primaryUrl)
                .replicaUrl(replicaUrl)
                .notes(notes)
                .acknowledged(false)
                .build();

        repository.save(event);
        log.info("[TOPOLOGY] Recorded {} event: notes={}", eventType, notes);
    }

    private String safeGet(java.util.function.Supplier<String> supplier) {
        try {
            return supplier.get();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
