package com.firstclub.notifications.webhooks.dlq.service.impl;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;
import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry.WebhookDlqStatus;
import com.firstclub.notifications.webhooks.dlq.repository.WebhookDlqRepository;
import com.firstclub.notifications.webhooks.dlq.service.WebhookDlqService;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookDelivery;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookDeliveryStatus;
import com.firstclub.notifications.webhooks.entity.MerchantWebhookEndpoint;
import com.firstclub.notifications.webhooks.repository.MerchantWebhookDeliveryRepository;
import com.firstclub.notifications.webhooks.repository.MerchantWebhookEndpointRepository;
import com.firstclub.payments.dlq.DlqFailureClass;
import com.firstclub.payments.dlq.PoisonMessageClassifier;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class WebhookDlqServiceImpl implements WebhookDlqService {

    static final String METRIC_INGEST   = "webhook.dlq.ingest.total";
    static final String METRIC_REPLAY   = "webhook.dlq.replay.total";
    static final String METRIC_POISONED = "webhook.dlq.poisoned.total";
    static final String METRIC_RESOLVED = "webhook.dlq.resolved.total";

    private final WebhookDlqRepository               dlqRepository;
    private final MerchantWebhookDeliveryRepository  deliveryRepository;
    private final MerchantWebhookEndpointRepository  endpointRepository;
    private final MeterRegistry                      meterRegistry;
    private final PoisonMessageClassifier            poisonMessageClassifier;

    private Counter ingestCounter;
    private Counter replayCounter;
    private Counter poisonedCounter;
    private Counter resolvedCounter;

    @PostConstruct
    void init() {
        ingestCounter   = meterRegistry.counter(METRIC_INGEST);
        replayCounter   = meterRegistry.counter(METRIC_REPLAY);
        poisonedCounter = meterRegistry.counter(METRIC_POISONED);
        resolvedCounter = meterRegistry.counter(METRIC_RESOLVED);
        meterRegistry.gauge("webhook.dlq.depth", dlqRepository, r -> r.countByStatus(WebhookDlqStatus.QUEUED));
    }

    @Override
    @Transactional
    public void ingest(Long deliveryId) {
        if (dlqRepository.findByDeliveryId(deliveryId).isPresent()) {
            log.debug("DLQ entry already exists for delivery {}, skipping ingest", deliveryId);
            return;
        }
        MerchantWebhookDelivery delivery = deliveryRepository.findById(deliveryId).orElse(null);
        if (delivery == null) {
            log.warn("Cannot ingest delivery {} into DLQ — delivery not found", deliveryId);
            return;
        }
        if (delivery.getStatus() != MerchantWebhookDeliveryStatus.GAVE_UP) {
            log.warn("Delivery {} is not in GAVE_UP state (status={}), skipping DLQ ingest",
                    deliveryId, delivery.getStatus());
            return;
        }

        Long merchantId = resolveMerchantId(delivery.getEndpointId());
        DlqFailureClass failureClass = poisonMessageClassifier.classify(
                delivery.getLastError(), delivery.getAttemptCount());
        WebhookDlqEntry entry = WebhookDlqEntry.builder()
                .deliveryId(deliveryId)
                .endpointId(delivery.getEndpointId())
                .merchantId(merchantId)
                .eventType(delivery.getEventType())
                .payload(delivery.getPayload())
                .signature(delivery.getSignature())
                .failureReason(delivery.getLastError())
                .lastResponseCode(delivery.getLastResponseCode())
                .originalAttemptCount(delivery.getAttemptCount())
                .replayCount(0)
                .status(WebhookDlqStatus.QUEUED)
                .failureClass(failureClass)
                .build();

        dlqRepository.save(entry);
        ingestCounter.increment();
        log.info("DLQ: ingested delivery {} (endpoint={}, eventType={})",
                deliveryId, delivery.getEndpointId(), delivery.getEventType());
    }

    @Override
    @Transactional
    public WebhookDlqEntry replay(Long dlqEntryId) {
        WebhookDlqEntry entry = dlqRepository.findById(dlqEntryId)
                .orElseThrow(() -> new IllegalArgumentException("DLQ entry not found: " + dlqEntryId));

        if (entry.getStatus() == WebhookDlqStatus.POISONED) {
            throw new IllegalStateException("DLQ entry " + dlqEntryId + " is POISONED — operator review required");
        }
        if (entry.getStatus() == WebhookDlqStatus.RESOLVED) {
            throw new IllegalStateException("DLQ entry " + dlqEntryId + " is already RESOLVED");
        }

        // Re-enqueue as a new PENDING delivery
        MerchantWebhookDelivery replay = MerchantWebhookDelivery.builder()
                .endpointId(entry.getEndpointId())
                .eventType(entry.getEventType())
                .payload(entry.getPayload())
                .signature(entry.getSignature())
                .status(MerchantWebhookDeliveryStatus.PENDING)
                .attemptCount(0)
                .nextAttemptAt(LocalDateTime.now())
                .build();
        deliveryRepository.save(replay);

        int newReplayCount = entry.getReplayCount() + 1;
        entry.setReplayCount(newReplayCount);
        entry.setLastReplayedAt(LocalDateTime.now());

        if (newReplayCount >= WebhookDlqEntry.MAX_REPLAYS) {
            entry.setStatus(WebhookDlqStatus.POISONED);
            poisonedCounter.increment();
            log.warn("DLQ entry {} POISONED after {} replays — requires operator intervention",
                    dlqEntryId, newReplayCount);
        } else {
            entry.setStatus(WebhookDlqStatus.REPLAYED);
            replayCounter.increment();
            log.info("DLQ entry {} replayed (replayCount={}/{}, newDeliveryId={})",
                    dlqEntryId, newReplayCount, WebhookDlqEntry.MAX_REPLAYS, replay.getId());
        }
        return dlqRepository.save(entry);
    }

    @Override
    @Transactional(readOnly = true)
    public List<WebhookDlqEntry> list(Long merchantId, String status, int limit) {
        int effectiveLimit = Math.min(limit > 0 ? limit : 50, 500);
        WebhookDlqStatus statusEnum = null;
        if (status != null && !status.isBlank()) {
            statusEnum = WebhookDlqStatus.valueOf(status.toUpperCase());
        }
        return dlqRepository.search(merchantId, statusEnum,
                PageRequest.of(0, effectiveLimit, Sort.by("createdAt").descending()));
    }

    @Override
    @Transactional(readOnly = true)
    public DlqSummary summary() {
        return new DlqSummary(
                dlqRepository.countByStatus(WebhookDlqStatus.QUEUED),
                dlqRepository.countByStatus(WebhookDlqStatus.REPLAYED),
                dlqRepository.countByStatus(WebhookDlqStatus.POISONED),
                dlqRepository.countByStatus(WebhookDlqStatus.RESOLVED));
    }

    @Override
    @Transactional
    public void resolve(Long dlqEntryId) {
        WebhookDlqEntry entry = dlqRepository.findById(dlqEntryId)
                .orElseThrow(() -> new IllegalArgumentException("DLQ entry not found: " + dlqEntryId));
        entry.setStatus(WebhookDlqStatus.RESOLVED);
        dlqRepository.save(entry);
        resolvedCounter.increment();
        log.info("DLQ entry {} manually resolved", dlqEntryId);
    }

    private Long resolveMerchantId(Long endpointId) {
        return endpointRepository.findById(endpointId)
                .map(MerchantWebhookEndpoint::getMerchantId)
                .orElse(null);
    }
}
