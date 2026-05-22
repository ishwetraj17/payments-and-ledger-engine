package com.firstclub.payments.recovery;

import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Scheduled recovery job that re-queries gateway status for payment attempts
 * stuck in the {@code UNKNOWN} state.
 *
 * <h3>Trigger condition</h3>
 * An attempt enters {@code UNKNOWN} when the gateway call timed out (or the
 * network was cut) before a definitive success/failure response was received.
 * This scheduler scans for attempts whose {@code started_at} is older than a
 * configurable threshold and delegates resolution to {@link PaymentOutcomeReconciler}.
 *
 * <h3>Singleton execution</h3>
 * Uses {@link SchedulerLockService} (advisory lock) and {@link PrimaryOnlySchedulerGuard}
 * to ensure only one application node runs the batch at a time.
 *
 * <h3>Configuration</h3>
 * <pre>
 *   payments.gateway.recovery.interval=PT5M          # How often the scheduler fires
 *   payments.gateway.recovery.stale-threshold-minutes=2  # Min age to be eligible
 * </pre>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GatewayTimeoutRecoveryScheduler {

    private static final String SCHEDULER_NAME = "gateway-timeout-recovery";

    private final PaymentOutcomeReconciler  paymentOutcomeReconciler;
    private final SchedulerLockService      schedulerLockService;
    private final PrimaryOnlySchedulerGuard primaryOnlySchedulerGuard;

    @Value("${payments.gateway.recovery.stale-threshold-minutes:2}")
    private int staleThresholdMinutes;

    /**
     * Runs every {@code payments.gateway.recovery.interval} (default 5 minutes).
     *
     * <p>Thin coordinator: acquires the advisory xact lock, then delegates to
     * {@link PaymentOutcomeReconciler#recoverAll} which is {@code NOT_SUPPORTED}.
     * The parked connection holds the advisory lock while each per-attempt
     * reconcile runs in its own short transaction with the gateway call outside
     * any connection lease.
     */
    @Scheduled(fixedDelayString = "${payments.gateway.recovery.interval:PT5M}")
    @Transactional
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void recoverTimeoutAttempts() {
        if (!primaryOnlySchedulerGuard.canRunScheduler(SCHEDULER_NAME)) {
            return;
        }
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME)) {
            log.debug("[{}] advisory lock not acquired — another node is running this batch", SCHEDULER_NAME);
            return;
        }
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(staleThresholdMinutes);
        paymentOutcomeReconciler.recoverAll(threshold);
    }
}
