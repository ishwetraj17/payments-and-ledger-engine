package com.firstclub.payments.dlq;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;
import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry.WebhookDlqStatus;
import com.firstclub.notifications.webhooks.dlq.repository.WebhookDlqRepository;
import com.firstclub.notifications.webhooks.dlq.service.WebhookDlqService;
import com.firstclub.payments.entity.DeadLetterMessage;
import com.firstclub.payments.repository.DeadLetterMessageRepository;
import com.firstclub.platform.ops.service.DlqOpsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Unified admin API for both outbox and webhook dead-letter queues.
 *
 * <p>Base path: {@code /api/v2/admin/dlq}
 *
 * <p>Provides a single pane of glass across both DLQ tables with failure-class
 * filtering, age-based lookups, replay, and discard operations.
 */
@RestController
@RequestMapping("/api/v2/admin/dlq")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Unified DLQ Admin", description = "Cross-queue dead-letter management with failure classification")
public class UnifiedDlqController {

    private final DeadLetterMessageRepository dlmRepo;
    private final WebhookDlqRepository        webhookDlqRepo;
    private final DlqOpsService               dlqOpsService;
    private final WebhookDlqService           webhookDlqService;

    // ── Unified list ─────────────────────────────────────────────────────────

    /**
     * GET /api/v2/admin/dlq
     *
     * <p>Returns all DLQ entries from both queues, sorted by age descending
     * (oldest first).  An optional {@code failureClass} query param filters to a
     * single classification.
     */
    @Operation(summary = "List all DLQ entries (both queues), sorted by age",
               description = "failureClass filter: TRANSIENT, PERMANENT, BUSINESS_REJECTED, EXTERNAL_DEPENDENCY, UNKNOWN")
    @GetMapping
    public ResponseEntity<List<DlqSummaryEntry>> listAll(
            @Parameter(description = "Filter by failure class")
            @RequestParam(required = false) String failureClass) {

        List<DlqSummaryEntry> result = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();

        // Outbox DLQ
        List<DeadLetterMessage> outboxEntries = dlmRepo.findAll();
        for (DeadLetterMessage msg : outboxEntries) {
            String fc = msg.getFailureClass() != null ? msg.getFailureClass().name() : "UNKNOWN";
            if (failureClass != null && !failureClass.equalsIgnoreCase(fc)) {
                continue;
            }
            long ageSeconds = Duration.between(msg.getCreatedAt(), now).getSeconds();
            result.add(new DlqSummaryEntry("OUTBOX", msg.getId(), fc,
                    msg.getCreatedAt(), ageSeconds, null, msg.getError()));
        }

        // Webhook DLQ — include QUEUED and REPLAYED (not RESOLVED)
        List<WebhookDlqEntry> webhookEntries = webhookDlqRepo.findAll();
        for (WebhookDlqEntry entry : webhookEntries) {
            if (entry.getStatus() == WebhookDlqStatus.RESOLVED) {
                continue;
            }
            String fc = entry.getFailureClass() != null ? entry.getFailureClass().name() : "UNKNOWN";
            if (failureClass != null && !failureClass.equalsIgnoreCase(fc)) {
                continue;
            }
            long ageSeconds = Duration.between(entry.getCreatedAt(), now).getSeconds();
            result.add(new DlqSummaryEntry("WEBHOOK", entry.getId(), fc,
                    entry.getCreatedAt(), ageSeconds, entry.getEventType(), entry.getFailureReason()));
        }

        result.sort(Comparator.comparingLong(DlqSummaryEntry::ageSeconds).reversed());
        return ResponseEntity.ok(result);
    }

    // ── Summary by failure class ─────────────────────────────────────────────

    /**
     * GET /api/v2/admin/dlq/summary
     *
     * <p>Returns count-by-failure-class for both queues.
     */
    @Operation(summary = "Count DLQ entries grouped by failure class (both queues)")
    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary() {
        Map<String, Long> outboxByClass = new LinkedHashMap<>();
        for (Object[] row : dlmRepo.countGroupedByFailureClass()) {
            String key = row[0] != null ? row[0].toString() : "UNKNOWN";
            outboxByClass.put(key, (Long) row[1]);
        }

        Map<String, Long> webhookByClass = webhookDlqRepo.findAll().stream()
                .filter(e -> e.getStatus() != WebhookDlqStatus.RESOLVED)
                .collect(Collectors.groupingBy(
                        e -> e.getFailureClass() != null ? e.getFailureClass().name() : "UNKNOWN",
                        Collectors.counting()));

        Map<String, Long> combined = new LinkedHashMap<>();
        outboxByClass.forEach((k, v) -> combined.merge(k, v, Long::sum));
        webhookByClass.forEach((k, v) -> combined.merge(k, v, Long::sum));

        return ResponseEntity.ok(Map.of(
                "outbox",   outboxByClass,
                "webhook",  webhookByClass,
                "combined", combined
        ));
    }

    // ── Bulk replay by failure class ─────────────────────────────────────────

    /**
     * POST /api/v2/admin/dlq/bulk-replay?failureClass=TRANSIENT&dryRun=false
     *
     * <p>Replays all TRANSIENT (or specified class) outbox DLQ entries in a
     * single operation.  Only TRANSIENT entries are safe for bulk replay;
     * PERMANENT entries must be replayed individually after investigation.
     *
     * <p>When {@code dryRun=true} the response contains the would-be count but
     * no entries are replayed.
     */
    @Operation(summary = "Bulk replay outbox DLQ entries by failure class",
               description = "Safe for TRANSIENT entries. PERMANENT entries are excluded unless explicitly requested. "
                           + "dryRun=true counts without replaying.")
    @PostMapping("/bulk-replay")
    public ResponseEntity<Map<String, Object>> bulkReplay(
            @Parameter(description = "Failure class to bulk-replay (default TRANSIENT)")
            @RequestParam(defaultValue = "TRANSIENT") String failureClass,
            @Parameter(description = "When true, count entries without replaying them")
            @RequestParam(defaultValue = "false") boolean dryRun,
            @Parameter(description = "Max entries to process in this call (default 200, max 1000)")
            @RequestParam(defaultValue = "200") int limit) {

        if (limit > 1000) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "limit must not exceed 1000"));
        }

        DlqFailureClass targetClass;
        try {
            targetClass = DlqFailureClass.valueOf(failureClass.toUpperCase());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Unknown failureClass: " + failureClass));
        }

        List<DeadLetterMessage> candidates = dlmRepo.findAll().stream()
                .filter(m -> targetClass.equals(m.getFailureClass()))
                .limit(limit)
                .toList();

        int total   = candidates.size();
        int replayed = 0;
        int failed  = 0;
        List<Long> failedIds = new ArrayList<>();

        if (!dryRun) {
            for (DeadLetterMessage msg : candidates) {
                try {
                    dlqOpsService.retryDlqEntry(msg.getId());
                    replayed++;
                } catch (Exception e) {
                    failed++;
                    failedIds.add(msg.getId());
                }
            }
        }

        return ResponseEntity.ok(Map.of(
                "failureClass", failureClass,
                "dryRun",       dryRun,
                "total",        total,
                "replayed",     dryRun ? 0 : replayed,
                "failed",       dryRun ? 0 : failed,
                "failedIds",    failedIds,
                "wouldReplay",  dryRun ? total : replayed
        ));
    }

    // ── Outbox DLQ operations ────────────────────────────────────────────────

    /**
     * POST /api/v2/admin/dlq/outbox/{id}/replay
     *
     * <p>Re-queues the outbox DLQ entry as a new outbox event and deletes the DLQ record.
     */
    @Operation(summary = "Replay an outbox DLQ entry", description = "Re-queues the payload as a new outbox event.")
    @PostMapping("/outbox/{id}/replay")
    public ResponseEntity<Object> replayOutbox(
            @Parameter(description = "DLQ entry ID") @PathVariable Long id) {

        return ResponseEntity.ok(dlqOpsService.retryDlqEntry(id));
    }

    /**
     * POST /api/v2/admin/dlq/outbox/{id}/discard
     *
     * <p>Deletes the outbox DLQ entry without re-queuing.
     */
    @Operation(summary = "Discard an outbox DLQ entry")
    @PostMapping("/outbox/{id}/discard")
    public ResponseEntity<Void> discardOutbox(
            @Parameter(description = "DLQ entry ID") @PathVariable Long id) {

        DeadLetterMessage entry = dlmRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("DLQ entry not found: " + id));
        dlmRepo.delete(entry);
        return ResponseEntity.noContent().build();
    }

    /**
     * GET /api/v2/admin/dlq/outbox/old?olderThanHours=24
     *
     * <p>Returns outbox DLQ entries older than the given threshold.
     */
    @Operation(summary = "List outbox DLQ entries older than a threshold")
    @GetMapping("/outbox/old")
    public ResponseEntity<List<DeadLetterMessage>> oldOutboxEntries(
            @Parameter(description = "Age threshold in hours (default 24)")
            @RequestParam(defaultValue = "24") int olderThanHours) {

        LocalDateTime threshold = LocalDateTime.now().minusHours(olderThanHours);
        return ResponseEntity.ok(dlmRepo.findOlderThan(threshold));
    }

    // ── Webhook DLQ operations ───────────────────────────────────────────────

    /**
     * POST /api/v2/admin/dlq/webhook/{id}/replay
     *
     * <p>Re-enqueues the webhook DLQ entry as a new pending delivery.
     */
    @Operation(summary = "Replay a webhook DLQ entry")
    @PostMapping("/webhook/{id}/replay")
    public ResponseEntity<WebhookDlqEntry> replayWebhook(
            @Parameter(description = "DLQ entry ID") @PathVariable Long id) {

        return ResponseEntity.ok(webhookDlqService.replay(id));
    }

    /**
     * POST /api/v2/admin/dlq/webhook/{id}/discard
     *
     * <p>Marks the webhook DLQ entry as RESOLVED without replaying.
     */
    @Operation(summary = "Discard (resolve) a webhook DLQ entry")
    @PostMapping("/webhook/{id}/discard")
    public ResponseEntity<Void> discardWebhook(
            @Parameter(description = "DLQ entry ID") @PathVariable Long id) {

        webhookDlqService.resolve(id);
        return ResponseEntity.noContent().build();
    }
}
