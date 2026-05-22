package com.firstclub.notifications.webhooks.dlq.service;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;

import java.util.List;

/**
 * Manages the webhook dead-letter queue: ingestion of GAVE_UP deliveries,
 * replay scheduling, and poison-detection.
 */
public interface WebhookDlqService {

    /**
     * Ingests a GAVE_UP delivery into the DLQ.
     * No-ops if the delivery is already in the DLQ.
     *
     * @param deliveryId the ID of the {@code GAVE_UP} delivery to ingest
     */
    void ingest(Long deliveryId);

    /**
     * Re-enqueues the DLQ entry as a new PENDING delivery.
     *
     * <p>Increments {@code replayCount}.  If the new count reaches
     * {@link WebhookDlqEntry#MAX_REPLAYS}, the entry is POISONED and no
     * further replays are allowed.
     *
     * @param dlqEntryId DLQ entry to replay
     * @throws IllegalArgumentException if the entry does not exist
     * @throws IllegalStateException    if the entry is POISONED or RESOLVED
     */
    WebhookDlqEntry replay(Long dlqEntryId);

    /**
     * Returns DLQ entries for a merchant, newest first.
     *
     * @param merchantId filter to one merchant, or {@code null} for all
     * @param status     filter by status string, or {@code null} for all
     * @param limit      maximum rows to return (capped at 500)
     */
    List<WebhookDlqEntry> list(Long merchantId, String status, int limit);

    /**
     * Returns per-status counts for the DLQ dashboard.
     */
    DlqSummary summary();

    /**
     * Marks a DLQ entry as RESOLVED (operator confirms the issue is fixed).
     *
     * @throws IllegalArgumentException if the entry does not exist
     */
    void resolve(Long dlqEntryId);

    record DlqSummary(long queued, long replayed, long poisoned, long resolved) {}
}
