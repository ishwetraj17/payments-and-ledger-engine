package com.firstclub.notifications.webhooks.dlq.controller;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;
import com.firstclub.notifications.webhooks.dlq.service.WebhookDlqService;
import com.firstclub.notifications.webhooks.dlq.service.WebhookDlqService.DlqSummary;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Internal admin API for the webhook dead-letter queue.
 *
 * <p>All endpoints require {@code ROLE_ADMIN} and are intentionally under
 * {@code /internal/} to signal that they must not be exposed on the public
 * edge proxy.
 *
 * <table>
 *   <tr><th>Method</th><th>Path</th><th>Description</th></tr>
 *   <tr><td>GET</td> <td>/internal/webhook-dlq</td>                   <td>List DLQ entries</td></tr>
 *   <tr><td>GET</td> <td>/internal/webhook-dlq/summary</td>           <td>Status counts</td></tr>
 *   <tr><td>POST</td><td>/internal/webhook-dlq/{id}/replay</td>       <td>Re-enqueue a DLQ entry</td></tr>
 *   <tr><td>POST</td><td>/internal/webhook-dlq/{id}/resolve</td>      <td>Mark resolved (operator cleared)</td></tr>
 *   <tr><td>POST</td><td>/internal/webhook-dlq/delivery/{id}/ingest</td><td>Manual ingest of a GAVE_UP delivery</td></tr>
 * </table>
 */
@RestController
@RequestMapping("/internal/webhook-dlq")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
@Tag(name = "Webhook DLQ — Internal", description = "Dead-letter queue management for GAVE_UP webhook deliveries")
public class WebhookDlqController {

    private final WebhookDlqService dlqService;

    @GetMapping
    @Operation(summary = "List webhook DLQ entries",
               description = "Returns DLQ entries, optionally filtered by merchantId and status.")
    public ResponseEntity<List<WebhookDlqEntry>> list(
            @RequestParam(required = false) Long merchantId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit) {
        return ResponseEntity.ok(dlqService.list(merchantId, status, limit));
    }

    @GetMapping("/summary")
    @Operation(summary = "Webhook DLQ summary",
               description = "Returns per-status counts (queued, replayed, poisoned, resolved).")
    public ResponseEntity<DlqSummary> summary() {
        return ResponseEntity.ok(dlqService.summary());
    }

    @PostMapping("/{id}/replay")
    @Operation(summary = "Replay a DLQ entry",
               description = "Re-enqueues the webhook payload as a new PENDING delivery. "
                           + "POISONED entries cannot be replayed without operator action.")
    public ResponseEntity<WebhookDlqEntry> replay(@PathVariable Long id) {
        return ResponseEntity.ok(dlqService.replay(id));
    }

    @PostMapping("/{id}/resolve")
    @Operation(summary = "Mark DLQ entry as resolved",
               description = "Marks the entry RESOLVED — use when the underlying issue was fixed out-of-band.")
    public ResponseEntity<Void> resolve(@PathVariable Long id) {
        dlqService.resolve(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/delivery/{deliveryId}/ingest")
    @Operation(summary = "Manually ingest a GAVE_UP delivery into the DLQ",
               description = "Use this when the poller has not yet swept the delivery but immediate action is needed.")
    public ResponseEntity<Void> ingest(@PathVariable Long deliveryId) {
        dlqService.ingest(deliveryId);
        return ResponseEntity.accepted().build();
    }
}
