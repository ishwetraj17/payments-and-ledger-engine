package com.firstclub.events.controller;

import com.firstclub.events.dto.EventListResponseDTO;
import com.firstclub.events.entity.DomainEvent;
import com.firstclub.events.replay.EventReplayService;
import com.firstclub.events.replay.ReplayExecutionResult;
import com.firstclub.events.replay.entity.ReplayExecution;
import com.firstclub.events.repository.DomainEventRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Admin endpoint for querying the domain event log with rich filters.
 *
 * <p>All operations require ADMIN role.
 * Base path: {@code /api/v2/admin/events}
 */
@RestController
@RequestMapping("/api/v2/admin/events")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Event Admin (V2)", description = "Query the domain event log with merchant and aggregate filters")
public class EventAdminController {

    private final DomainEventRepository domainEventRepository;
    private final EventReplayService    eventReplayService;

    /**
     * GET /api/v2/admin/events
     *
     * <p>All filters are optional and can be combined freely.
     * Results are ordered by {@code createdAt DESC} by default.
     */
    @Operation(summary = "List domain events with optional filters")
    @GetMapping
    public ResponseEntity<Page<EventListResponseDTO>> list(
            @Parameter(description = "Filter by merchant ID")
            @RequestParam(required = false) Long merchantId,

            @Parameter(description = "Filter by exact event type, e.g. INVOICE_CREATED")
            @RequestParam(required = false) String eventType,

            @Parameter(description = "Filter by aggregate type, e.g. Subscription")
            @RequestParam(required = false) String aggregateType,

            @Parameter(description = "Filter by aggregate ID")
            @RequestParam(required = false) String aggregateId,

            @Parameter(description = "Window start (ISO-8601)")
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,

            @Parameter(description = "Window end (ISO-8601)")
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,

            @PageableDefault(size = 50, sort = "created_at", direction = Sort.Direction.DESC)
            Pageable pageable) {

        Page<DomainEvent> page = domainEventRepository.findWithFilters(
                merchantId, eventType, aggregateType, aggregateId, from, to, pageable);

        return ResponseEntity.ok(page.map(EventListResponseDTO::from));
    }

    // ── Tracked replay (V91) ─────────────────────────────────────────────────

    /**
     * POST /api/v2/admin/events/replay
     *
     * <p>Starts a cursor-resumable replay over a contiguous event ID range.
     * Returns a {@link ReplayExecutionResult} with counts and the execution ID.
     */
    @Operation(summary = "Start a tracked event replay by ID range",
               description = "Replays events with IDs in [fromEventId, toEventId]. "
                           + "Optional eventType and merchantId filters narrow the set. "
                           + "dryRun=true runs safety checks without persisting new events.")
    @PostMapping("/replay")
    public ResponseEntity<ReplayExecutionResult> startReplay(
            @Parameter(description = "Inclusive lower event ID bound") @RequestParam Long fromEventId,
            @Parameter(description = "Inclusive upper event ID bound") @RequestParam Long toEventId,
            @Parameter(description = "Optional event type filter") @RequestParam(required = false) String eventType,
            @Parameter(description = "Optional merchant ID filter") @RequestParam(required = false) Long merchantId,
            @Parameter(description = "When true, safety checks run but no replay rows are written")
            @RequestParam(defaultValue = "false") boolean dryRun) {

        ReplayExecutionResult result = eventReplayService.replayWithTracking(
                fromEventId, toEventId, eventType, merchantId,
                "admin-api", dryRun);
        return ResponseEntity.accepted().body(result);
    }

    /**
     * GET /api/v2/admin/events/replay/{executionId}
     *
     * <p>Returns the replay execution record for {@code executionId}.
     */
    @Operation(summary = "Get a replay execution by ID")
    @GetMapping("/replay/{executionId}")
    public ResponseEntity<ReplayExecution> getReplayExecution(
            @Parameter(description = "Execution ID") @PathVariable Long executionId) {

        return eventReplayService.getExecution(executionId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * GET /api/v2/admin/events/replay?status=RUNNING
     *
     * <p>Lists executions filtered by status (PENDING, RUNNING, DONE, FAILED, CANCELLED).
     */
    @Operation(summary = "List replay executions by status")
    @GetMapping("/replay")
    public ResponseEntity<List<ReplayExecution>> listReplayExecutions(
            @Parameter(description = "Status filter, e.g. RUNNING, DONE, FAILED")
            @RequestParam(required = false) String status) {

        if (status != null && !status.isBlank()) {
            return ResponseEntity.ok(eventReplayService.listExecutionsByStatus(status.toUpperCase()));
        }
        return ResponseEntity.ok(eventReplayService.listExecutionsByStatus("RUNNING"));
    }

    /**
     * POST /api/v2/admin/events/replay/{executionId}/cancel
     *
     * <p>Signals an in-flight replay to stop at the next page boundary.
     * Already-replayed events are not rolled back.  Returns 200 if the signal
     * was registered, 404 if no such execution is currently running.
     */
    @Operation(summary = "Cancel an in-flight replay execution",
               description = "Sets a cancellation flag; the execution stops at the next page boundary. "
                           + "Already-replayed events are not rolled back.")
    @PostMapping("/replay/{executionId}/cancel")
    public ResponseEntity<Object> cancelReplay(
            @Parameter(description = "Execution ID to cancel") @PathVariable Long executionId) {

        boolean signalled = eventReplayService.cancelReplay(executionId);
        if (!signalled) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(java.util.Map.of(
                "executionId", executionId,
                "message", "Cancellation signal registered — execution will stop at next page boundary"
        ));
    }
}
