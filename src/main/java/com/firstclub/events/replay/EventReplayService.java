package com.firstclub.events.replay;

import com.firstclub.events.entity.DomainEvent;
import com.firstclub.events.replay.entity.ReplayAuditLogEntry;
import com.firstclub.events.replay.entity.ReplayExecution;
import com.firstclub.events.replay.repository.ReplayAuditLogRepository;
import com.firstclub.events.replay.repository.ReplayExecutionRepository;
import com.firstclub.events.repository.DomainEventRepository;
import com.firstclub.events.schema.DomainEventEnvelope;
import com.firstclub.events.schema.PayloadMigrationRegistry;
import com.firstclub.events.schema.SchemaCompatibilityValidator;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates schema-aware, idempotency-guarded replay of domain events.
 *
 * <h3>Replay flow</h3>
 * <ol>
 *   <li>Load the original event from the repository.</li>
 *   <li>Run a {@link ReplaySafetyService} pre-flight check — abort early if
 *       blocked by policy or loop-detection.</li>
 *   <li>Wrap the event in a {@link DomainEventEnvelope} to run the migration
 *       pipeline if the stored {@code schema_version} lags behind.</li>
 *   <li>Append a new {@link DomainEvent} row with {@code replayed=true},
 *       {@code replayedAt=now()}, {@code originalEventId} pointing at the source,
 *       and the migrated payload at the current schema version.</li>
 * </ol>
 *
 * <p>The original event is <em>never modified</em> — the domain event table
 * remains append-only from the perspective of event content.
 */
@Service
@RequiredArgsConstructor
@Slf4j
@Transactional
public class EventReplayService {

    private static final int REPLAY_PAGE_SIZE        = 200;
    private static final int CHECKPOINT_INTERVAL     = 50;
    /** Hard cap on concurrent tracked replay executions to prevent CPU/DB overload. */
    static final int MAX_CONCURRENT_REPLAYS = 3;

    private final DomainEventRepository        domainEventRepository;
    private final PayloadMigrationRegistry     migrationRegistry;
    private final ReplaySafetyService          replaySafetyService;
    private final ReplayExecutionRepository    executionRepository;
    private final SchemaCompatibilityValidator schemaCompatibilityValidator;
    private final ReplayAuditLogRepository     auditLogRepository;

    /** Optional — null only in rare test configurations that pre-date Phase 4 metrics wiring. Package-private for test injection. */
    @Autowired(required = false)
    ReplayMetricsService replayMetricsService;

    /** In-flight cancellation signals keyed by executionId. Set to true to request stop. */
    private final ConcurrentMap<Long, AtomicBoolean> cancellationFlags = new ConcurrentHashMap<>();

    /** In-flight pause signals keyed by executionId. Set to true to request pause at next page boundary. */
    private final ConcurrentMap<Long, AtomicBoolean> pauseSignals = new ConcurrentHashMap<>();

    // ── Single-event replay ───────────────────────────────────────────────────

    /**
     * Replays a single domain event by its primary key.
     *
     * @param eventId primary key of the original event
     * @return result indicating whether the event was replayed or skipped
     * @throws EntityNotFoundException if no event exists with {@code eventId}
     */
    public ReplayResult replay(Long eventId) {
        DomainEvent original = domainEventRepository.findById(eventId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "DomainEvent not found: " + eventId));
        return replayEvent(original);
    }

    // ── Range replay ─────────────────────────────────────────────────────────

    /**
     * Replays all events matching the time window and optional filters in
     * {@code request}.
     *
     * <p>Events blocked by safety checks are included in the result with
     * {@code replayed=false} and a {@code skipReason}; they do not abort the
     * rest of the range.
     *
     * @return one {@link ReplayResult} per matched event, in {@code createdAt DESC} order
     */
    public List<ReplayResult> replayRange(ReplayRangeRequest request) {
        List<DomainEvent> events = domainEventRepository.findWithFilters(
                request.merchantId(),
                request.eventType(),
                null,
                null,
                request.from(),
                request.to(),
                Pageable.unpaged()
        ).getContent();

        log.info("ReplayRange: {} candidate event(s) from={} to={} eventType={} merchantId={}",
                events.size(), request.from(), request.to(),
                request.eventType(), request.merchantId());

        List<ReplayResult> results = events.stream()
                .map(this::replayEvent)
                .toList();

        long replayed = results.stream().filter(ReplayResult::replayed).count();
        log.info("ReplayRange complete: {}/{} event(s) replayed", replayed, results.size());
        return results;
    }

    // ── Tracked replay (V91) ─────────────────────────────────────────────────

    /**
     * Runs a paginated, cursor-resumable replay over a range of event IDs and
     * records all progress in a {@link ReplayExecution} row.
     *
     * <p>Events are loaded in pages of {@value #REPLAY_PAGE_SIZE}.  The
     * {@code lastCursor} is checkpointed every {@value #CHECKPOINT_INTERVAL}
     * events in a REQUIRES_NEW transaction so partial progress survives failures.
     *
     * <p>When {@code dryRun=true}, safety checks run and counts accumulate but
     * no new event rows are persisted.
     *
     * @param fromEventId  inclusive lower bound of the event ID range
     * @param toEventId    inclusive upper bound
     * @param eventType    optional event-type filter (null = all types)
     * @param merchantId   optional merchant filter (null = all merchants)
     * @param initiatedBy  identity of the requesting operator
     * @param dryRun       when true, no replay rows are written
     * @return summary counts and the execution ID
     */
    /**
     * Signals an in-flight replay to stop at the next page boundary.
     * The execution is marked CANCELLED; already-replayed events are not rolled back.
     *
     * @param executionId the replay execution to cancel
     * @return true if a cancellation signal was registered, false if no such execution is running
     */
    public boolean cancelReplay(Long executionId) {
        AtomicBoolean flag = cancellationFlags.get(executionId);
        if (flag == null) {
            return false;
        }
        flag.set(true);
        log.info("[REPLAY] Cancellation requested for executionId={}", executionId);
        return true;
    }

    /**
     * Signals an in-flight replay to pause at the next page boundary.
     * The execution is marked PAUSED with last_cursor preserved; it can be resumed later.
     *
     * @param executionId the replay execution to pause
     * @return true if the pause signal was registered, false if no such execution is running
     */
    public boolean pauseReplay(Long executionId) {
        AtomicBoolean flag = pauseSignals.get(executionId);
        if (flag == null) {
            return false;
        }
        flag.set(true);
        log.info("[REPLAY] Pause requested for executionId={}", executionId);
        return true;
    }

    /**
     * Resumes a PAUSED replay execution from its last_cursor.
     *
     * @param executionId the PAUSED execution to resume
     * @return result summary from the resumed execution
     * @throws IllegalArgumentException if the execution is not in PAUSED status
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReplayExecutionResult resumeReplay(Long executionId) {
        ReplayExecution paused = executionRepository.findById(executionId)
                .orElseThrow(() -> new IllegalArgumentException("Execution not found: " + executionId));
        if (!"PAUSED".equals(paused.getStatus())) {
            throw new IllegalArgumentException(
                    "Execution " + executionId + " is not PAUSED (status=" + paused.getStatus() + ")");
        }
        long resumeFrom = paused.getLastCursor() != null ? paused.getLastCursor() + 1 : paused.getFromEventId();
        log.info("[REPLAY] Resuming executionId={} from cursor={} to={}", executionId, resumeFrom, paused.getToEventId());

        // Update status back to RUNNING and clear completedAt
        markExecutionResumed(executionId);

        return replayWithTrackingInternal(executionId, resumeFrom, paused.getToEventId(),
                paused.getEventType(), paused.getMerchantId(),
                "resume:" + (paused.getInitiatedBy() != null ? paused.getInitiatedBy() : "admin"),
                paused.isDryRun());
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReplayExecutionResult replayWithTracking(Long fromEventId,
                                                    Long toEventId,
                                                    String eventType,
                                                    Long merchantId,
                                                    String initiatedBy,
                                                    boolean dryRun) {
        // Concurrency cap — prevent accidental parallel flood
        long activeCount = executionRepository.countByStatus("RUNNING");
        if (activeCount >= MAX_CONCURRENT_REPLAYS) {
            throw new IllegalStateException(
                    "Too many concurrent replays (" + activeCount + "/" + MAX_CONCURRENT_REPLAYS
                    + "). Wait for an existing execution to complete or cancel one.");
        }

        String ref = UUID.randomUUID().toString();

        ReplayExecution execution = ReplayExecution.builder()
                .executionRef(ref)
                .status("RUNNING")
                .fromEventId(fromEventId)
                .toEventId(toEventId)
                .eventType(eventType)
                .merchantId(merchantId)
                .dryRun(dryRun)
                .initiatedBy(initiatedBy)
                .build();
        execution = saveExecution(execution);
        Long executionId = execution.getId();

        if (replayMetricsService != null) replayMetricsService.recordStarted();

        return replayWithTrackingInternal(executionId, fromEventId, toEventId,
                eventType, merchantId, initiatedBy, dryRun);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    ReplayExecutionResult replayWithTrackingInternal(Long executionId,
                                                     Long fromEventId,
                                                     Long toEventId,
                                                     String eventType,
                                                     Long merchantId,
                                                     String initiatedBy,
                                                     boolean dryRun) {
        String ref = executionRepository.findById(executionId)
                .map(ReplayExecution::getExecutionRef)
                .orElse("unknown");

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        AtomicBoolean pauseFlag  = new AtomicBoolean(false);
        cancellationFlags.put(executionId, cancelFlag);
        pauseSignals.put(executionId, pauseFlag);

        int totalCandidate = 0;
        int totalReplayed  = 0;
        int totalBlocked   = 0;
        int totalFailed    = 0;
        int sinceCheckpoint = 0;
        long cursor = fromEventId;
        List<ReplayAuditLogEntry> auditBatch = new ArrayList<>();

        log.info("ReplayWithTracking: executionId={} ref={} from={} to={} eventType={} merchantId={} dryRun={}",
                executionId, ref, fromEventId, toEventId, eventType, merchantId, dryRun);

        try {
            while (cursor <= toEventId) {
                if (cancelFlag.get()) {
                    log.info("[REPLAY] Execution {} cancelled at cursor={}", executionId, cursor);
                    finaliseExecution(executionId, "CANCELLED", "Cancelled by operator",
                            totalCandidate, totalReplayed, totalBlocked, totalFailed, cursor - 1);
                    flushAuditBatch(new ArrayList<>(auditBatch));
                    auditBatch.clear();
                    if (replayMetricsService != null) replayMetricsService.recordCompleted("CANCELLED");
                    return new ReplayExecutionResult(executionId, ref, totalReplayed, totalBlocked, totalFailed, dryRun);
                }

                if (pauseFlag.get()) {
                    log.info("[REPLAY] Execution {} paused at cursor={}", executionId, cursor);
                    finaliseExecution(executionId, "PAUSED", "Paused by operator",
                            totalCandidate, totalReplayed, totalBlocked, totalFailed, cursor - 1);
                    flushAuditBatch(new ArrayList<>(auditBatch));
                    auditBatch.clear();
                    if (replayMetricsService != null) replayMetricsService.recordCompleted("PAUSED");
                    return new ReplayExecutionResult(executionId, ref, totalReplayed, totalBlocked, totalFailed, dryRun);
                }

                Page<DomainEvent> page = domainEventRepository.findByIdRangeWithFilters(
                        cursor, toEventId, eventType, merchantId,
                        PageRequest.of(0, REPLAY_PAGE_SIZE));

                if (page.isEmpty()) {
                    break;
                }

                totalCandidate += page.getNumberOfElements();

                for (DomainEvent event : page.getContent()) {
                    String auditOutcome   = null;
                    String auditSkipReason = null;
                    String auditErrorMsg   = null;
                    try {
                        ReplaySafetyService.ReplaySafetyCheckResult safety =
                                replaySafetyService.checkCanReplay(event);
                        if (!safety.allowed()) {
                            totalBlocked++;
                            auditOutcome    = "BLOCKED";
                            auditSkipReason = safety.reason();
                        } else if (!dryRun) {
                            replayEvent(event);
                            totalReplayed++;
                            auditOutcome = "REPLAYED";
                        } else {
                            totalReplayed++;
                            auditOutcome = "DRY_RUN";
                        }
                    } catch (Exception e) {
                        log.warn("ReplayWithTracking: event {} failed: {}", event.getId(), e.getMessage());
                        totalFailed++;
                        auditOutcome  = "FAILED";
                        auditErrorMsg = e.getMessage() != null
                                ? e.getMessage().substring(0, Math.min(e.getMessage().length(), 2000))
                                : null;
                    }

                    auditBatch.add(ReplayAuditLogEntry.builder()
                            .executionId(executionId)
                            .originalEventId(event.getId())
                            .eventType(event.getEventType())
                            .merchantId(event.getMerchantId())
                            .outcome(auditOutcome)
                            .skipReason(auditSkipReason)
                            .errorMessage(auditErrorMsg)
                            .build());
                    if (replayMetricsService != null && auditOutcome != null) {
                        replayMetricsService.recordEventOutcome(auditOutcome);
                    }

                    cursor = event.getId() + 1;
                    sinceCheckpoint++;

                    if (sinceCheckpoint >= CHECKPOINT_INTERVAL) {
                        List<ReplayAuditLogEntry> toFlush = new ArrayList<>(auditBatch);
                        auditBatch.clear();
                        checkpointCursor(executionId, cursor - 1,
                                totalCandidate, totalReplayed, totalBlocked, totalFailed);
                        flushAuditBatch(toFlush);
                        sinceCheckpoint = 0;
                    }
                }

                if (!page.hasNext()) {
                    break;
                }
            }

            finaliseExecution(executionId, "DONE", null,
                    totalCandidate, totalReplayed, totalBlocked, totalFailed, cursor - 1);
            if (!auditBatch.isEmpty()) {
                flushAuditBatch(new ArrayList<>(auditBatch));
                auditBatch.clear();
            }

            if (replayMetricsService != null) replayMetricsService.recordCompleted("DONE");
            log.info("ReplayWithTracking complete: executionId={} replayed={} blocked={} failed={} dryRun={}",
                    executionId, totalReplayed, totalBlocked, totalFailed, dryRun);

        } catch (Exception e) {
            log.error("ReplayWithTracking FAILED: executionId={}", executionId, e);
            finaliseExecution(executionId, "FAILED", e.getMessage(),
                    totalCandidate, totalReplayed, totalBlocked, totalFailed, cursor - 1);
            if (!auditBatch.isEmpty()) {
                flushAuditBatch(new ArrayList<>(auditBatch));
                auditBatch.clear();
            }
            if (replayMetricsService != null) replayMetricsService.recordCompleted("FAILED");
        } finally {
            cancellationFlags.remove(executionId);
            pauseSignals.remove(executionId);
        }

        return new ReplayExecutionResult(executionId, ref, totalReplayed, totalBlocked, totalFailed, dryRun);
    }

    /**
     * Returns the execution record for {@code executionId}.
     */
    @Transactional(readOnly = true)
    public Optional<ReplayExecution> getExecution(Long executionId) {
        return executionRepository.findById(executionId);
    }

    /**
     * Returns the execution record for the given idempotency reference.
     */
    @Transactional(readOnly = true)
    public Optional<ReplayExecution> getExecutionByRef(String executionRef) {
        return executionRepository.findByExecutionRef(executionRef);
    }

    /**
     * Returns executions filtered by status, newest first.
     */
    @Transactional(readOnly = true)
    public List<ReplayExecution> listExecutionsByStatus(String status) {
        return executionRepository.findByStatusOrderByStartedAtDesc(status);
    }

    // ── Checkpoint helpers — REQUIRES_NEW so progress commits independently ──

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ReplayExecution saveExecution(ReplayExecution execution) {
        return executionRepository.save(execution);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void checkpointCursor(Long executionId, long cursor,
                                  int candidate, int replayed, int blocked, int failed) {
        executionRepository.findById(executionId).ifPresent(exec -> {
            exec.setLastCursor(cursor);
            exec.setTotalCandidate(candidate);
            exec.setTotalReplayed(replayed);
            exec.setTotalBlocked(blocked);
            exec.setTotalFailed(failed);
            executionRepository.save(exec);
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finaliseExecution(Long executionId, String status, String errorMessage,
                                   int candidate, int replayed, int blocked, int failed,
                                   long lastCursor) {
        executionRepository.findById(executionId).ifPresent(exec -> {
            exec.setStatus(status);
            exec.setCompletedAt(LocalDateTime.now());
            exec.setLastCursor(lastCursor);
            exec.setTotalCandidate(candidate);
            exec.setTotalReplayed(replayed);
            exec.setTotalBlocked(blocked);
            exec.setTotalFailed(failed);
            if (errorMessage != null) {
                exec.setErrorMessage(errorMessage.substring(
                        0, Math.min(errorMessage.length(), 2000)));
            }
            executionRepository.save(exec);
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markExecutionResumed(Long executionId) {
        executionRepository.findById(executionId).ifPresent(exec -> {
            exec.setStatus("RUNNING");
            exec.setCompletedAt(null);
            executionRepository.save(exec);
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void flushAuditBatch(List<ReplayAuditLogEntry> entries) {
        if (!entries.isEmpty()) {
            auditLogRepository.saveAll(entries);
        }
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    private ReplayResult replayEvent(DomainEvent original) {
        ReplaySafetyService.ReplaySafetyCheckResult safety =
                replaySafetyService.checkCanReplay(original);

        if (!safety.allowed()) {
            log.info("Replay skipped: eventId={} reason={}", original.getId(), safety.reason());
            return ReplayResult.skipped(original.getId(), original.getEventType(), safety.reason());
        }

        DomainEventEnvelope envelope = DomainEventEnvelope.wrap(original, migrationRegistry);

        // Schema version-jump check — warn if consumers at intermediate versions may break
        int storedVersion  = original.getSchemaVersion();
        int currentVersion = envelope.currentSchemaVersion();
        java.util.List<String> versionWarnings =
                schemaCompatibilityValidator.validateVersionJump(storedVersion, currentVersion);
        if (!versionWarnings.isEmpty()) {
            log.warn("[REPLAY] Schema version warnings for eventId={} eventType={}: {}",
                    original.getId(), original.getEventType(), versionWarnings);
        }

        LocalDateTime now = LocalDateTime.now();

        DomainEvent replayEvent = DomainEvent.builder()
                .eventType(original.getEventType())
                .payload(envelope.effectivePayload())
                .schemaVersion(envelope.currentSchemaVersion())
                .eventVersion(original.getEventVersion())
                .correlationId(original.getCorrelationId())
                .causationId(String.valueOf(original.getId()))
                .aggregateType(original.getAggregateType())
                .aggregateId(original.getAggregateId())
                .merchantId(original.getMerchantId())
                .replayed(true)
                .replayedAt(now)
                .originalEventId(original.getId())
                .build();

        DomainEvent saved = domainEventRepository.save(replayEvent);

        log.info("Replayed: originalEventId={} replayEventId={} eventType={} wasMigrated={}",
                original.getId(), saved.getId(), original.getEventType(), envelope.wasMigrated());

        return ReplayResult.replayed(
                original.getId(), saved.getId(),
                original.getEventType(), envelope.wasMigrated());
    }
}
