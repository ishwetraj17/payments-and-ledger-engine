package com.firstclub.notifications.webhooks;

import com.firstclub.notifications.webhooks.service.MerchantWebhookDeliveryService;
import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Polls for and dispatches due outbound webhook deliveries every 60 seconds.
 *
 * <p>Runs independently of the dunning schedulers (initial delay = 135 s)
 * to avoid thundering-herd effects at startup.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class MerchantWebhookDeliveryScheduler {

    private static final String SCHEDULER_NAME = "merchant-webhook-delivery";

    private final MerchantWebhookDeliveryService deliveryService;
    private final SchedulerLockService schedulerLockService;
    private final PrimaryOnlySchedulerGuard primaryOnlySchedulerGuard;
    private final SchedulerMetrics schedulerMetrics;

    @Scheduled(fixedRate = 60_000, initialDelay = 135_000)
    @Transactional
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void processDeliveries() {
        if (!primaryOnlySchedulerGuard.canRunScheduler(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            return;
        }
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            log.debug("[{}] advisory lock not acquired — another node is running this batch", SCHEDULER_NAME);
            return;
        }
        schedulerMetrics.run(SCHEDULER_NAME, () -> {
            log.debug("Polling for due merchant webhook deliveries");
            deliveryService.retryDueDeliveries();
        });
    }
}
