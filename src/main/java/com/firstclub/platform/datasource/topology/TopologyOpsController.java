package com.firstclub.platform.datasource.topology;

import com.firstclub.platform.datasource.ReplicaLagDetector;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Admin REST controller for topology observability and event management.
 *
 * <h3>Endpoints</h3>
 * <ul>
 *   <li>{@code GET  /admin/topology/events}           — list unacknowledged topology events</li>
 *   <li>{@code POST /admin/topology/events/{id}/acknowledge} — mark an event acknowledged</li>
 *   <li>{@code GET  /admin/topology/status}           — current primary/replica health summary</li>
 * </ul>
 */
@RestController
@RequestMapping("/admin/topology")
@RequiredArgsConstructor
@Slf4j
public class TopologyOpsController {

    private final TopologyEventLogRepository   eventRepository;
    private final DatabaseTopologyProvider     topologyProvider;
    private final ObjectProvider<ReplicaLagDetector> lagDetectorProvider;

    /**
     * Returns all unacknowledged topology change events, newest first.
     */
    @GetMapping("/events")
    public ResponseEntity<List<TopologyEventLog>> listUnacknowledgedEvents() {
        List<TopologyEventLog> events = eventRepository.findByAcknowledgedFalseOrderByDetectedAtDesc();
        return ResponseEntity.ok(events);
    }

    /**
     * Marks a topology event as acknowledged by an operator.
     *
     * @param id the topology event ID
     * @return 200 OK with the updated event, or 404 if not found
     */
    @PostMapping("/events/{id}/acknowledge")
    public ResponseEntity<TopologyEventLog> acknowledgeEvent(@PathVariable Long id) {
        Optional<TopologyEventLog> opt = eventRepository.findById(id);
        if (opt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        TopologyEventLog event = opt.get();
        event.setAcknowledged(true);
        eventRepository.save(event);
        log.info("[TOPOLOGY-OPS] Event {} acknowledged", id);
        return ResponseEntity.ok(event);
    }

    /**
     * Returns a summary of the current primary/replica health from the topology
     * provider and lag detector.
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> topologyStatus() {
        ReplicaLagDetector lagDetector = lagDetectorProvider.getIfAvailable();

        boolean replicaHealthy   = topologyProvider.isReplicaHealthy();
        long    replayLagSeconds = lagDetector != null ? lagDetector.currentReplayLagSeconds() : -1L;
        long    writeLagSeconds  = lagDetector != null ? lagDetector.currentWriteLagSeconds()  : -1L;
        boolean replicaSafe      = lagDetector != null ? lagDetector.isReplicaSafe()           : false;

        long unacknowledgedCount = eventRepository.findByAcknowledgedFalseOrderByDetectedAtDesc().size();

        Map<String, Object> status = Map.of(
            "primaryUrl",            topologyProvider.primaryUrl(),
            "replicaUrl",            topologyProvider.replicaUrl().orElse("none"),
            "replicaHealthy",        replicaHealthy,
            "replicaSafe",           replicaSafe,
            "replayLagSeconds",      replayLagSeconds,
            "writeLagSeconds",       writeLagSeconds,
            "unacknowledgedEvents",  unacknowledgedCount,
            "asOf",                  LocalDateTime.now().toString()
        );

        return ResponseEntity.ok(status);
    }
}
