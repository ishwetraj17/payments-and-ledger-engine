package com.firstclub.notifications.webhooks.dlq.scheduler;

import com.firstclub.notifications.webhooks.dlq.repository.WebhookDlqRepository;
import com.firstclub.notifications.webhooks.dlq.service.WebhookDlqService;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookDeliveryStatus;
import com.firstclub.notifications.webhooks.repository.MerchantWebhookDeliveryRepository;
import com.firstclub.platform.datasource.WorkloadContext;
import com.firstclub.platform.datasource.WorkloadType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Periodically sweeps {@code GAVE_UP} webhook deliveries and ingests them into the DLQ.
 *
 * <p>The poller queries for GAVE_UP delivery IDs that are not yet present in
 * {@code webhook_dlq_entries}, then calls {@link WebhookDlqService#ingest} for each.
 * It intentionally processes a capped batch per run to avoid large transactions.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WebhookDlqPoller {

    private static final int BATCH_SIZE = 100;

    private final MerchantWebhookDeliveryRepository deliveryRepository;
    private final WebhookDlqRepository              dlqRepository;
    private final WebhookDlqService                 dlqService;

    /**
     * Runs every 5 minutes, initial delay 90 seconds (avoids startup race with delivery scheduler).
     */
    @Scheduled(fixedRate = 300_000, initialDelay = 90_000)
    public void sweepGaveUpDeliveries() {
        try (var ctx = WorkloadContext.with(WorkloadType.SCHEDULER)) {
            doSweep();
        }
    }

    private void doSweep() {
        // Load a page of GAVE_UP delivery IDs
        List<Long> gaveUpIds = deliveryRepository.findIdsByStatus(
                MerchantWebhookDeliveryStatus.GAVE_UP, PageRequest.of(0, BATCH_SIZE));

        if (gaveUpIds.isEmpty()) {
            return;
        }

        // Filter out already-ingested deliveries
        List<Long> alreadyQueued = dlqRepository.findExistingDeliveryIds(gaveUpIds);
        List<Long> toIngest = gaveUpIds.stream()
                .filter(id -> !alreadyQueued.contains(id))
                .toList();

        if (toIngest.isEmpty()) {
            return;
        }

        log.info("WebhookDlqPoller: ingesting {} new GAVE_UP deliveries into DLQ", toIngest.size());
        int ingested = 0;
        for (Long deliveryId : toIngest) {
            try {
                dlqService.ingest(deliveryId);
                ingested++;
            } catch (Exception e) {
                log.error("WebhookDlqPoller: failed to ingest delivery {} into DLQ", deliveryId, e);
            }
        }
        if (ingested > 0) {
            log.info("WebhookDlqPoller: ingested {}/{} deliveries", ingested, toIngest.size());
        }
    }
}
