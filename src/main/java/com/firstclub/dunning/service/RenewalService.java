package com.firstclub.dunning.service;

import com.firstclub.billing.dto.InvoiceDTO;
import com.firstclub.billing.service.InvoiceService;
import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.port.PaymentGatewayPort;
import com.firstclub.dunning.port.PaymentGatewayPort.ChargeOutcome;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import com.firstclub.membership.entity.Subscription;
import com.firstclub.membership.entity.Subscription.SubscriptionStatus;
import com.firstclub.membership.entity.SubscriptionHistory;
import com.firstclub.membership.exception.MembershipException;
import com.firstclub.membership.repository.SubscriptionHistoryRepository;
import com.firstclub.membership.repository.SubscriptionRepository;
import com.firstclub.payments.dto.PaymentIntentDTO;
import com.firstclub.payments.service.PaymentIntentService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.micrometer.core.instrument.Timer;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Manages the renewal lifecycle for auto-renewing subscriptions.
 *
 * <p>Called by {@link RenewalScheduler} for subscriptions whose
 * {@code next_renewal_at} timestamp has elapsed.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RenewalService {

    private final SubscriptionRepository        subscriptionRepository;
    private final SubscriptionHistoryRepository historyRepository;
    private final InvoiceService                invoiceService;
    private final PaymentIntentService          paymentIntentService;
    private final DunningAttemptRepository      dunningAttemptRepository;
    private final PaymentGatewayPort            paymentGatewayPort;
    private final PlatformTransactionManager    transactionManager;
    private final MeterRegistry                 meterRegistry;

    private static final int RENEWAL_CURSOR_BATCH = 200;

    /** Retry offsets from the moment the renewal charge fails. */
    static final List<Duration> DUNNING_OFFSETS = List.of(
            Duration.ofHours(1),
            Duration.ofHours(6),
            Duration.ofHours(24),
            Duration.ofDays(3)
    );

    // Carries committed Phase A state into Phase B and Phase C.
    private record PhaseAOutcome(Long invoiceId, Long piId, LocalDateTime periodEnd) {}

    // -------------------------------------------------------------------------
    // Query — used by the scheduler
    // -------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<Subscription> findDueForRenewal() {
        return subscriptionRepository.findDueForRenewal(LocalDateTime.now());
    }

    /**
     * Drives the full renewal batch using keyset-cursor pagination so no single
     * read transaction loads an unbounded result set.  Each page is a short read
     * transaction; each item runs through the existing 3-phase
     * {@link #processRenewal} under its own independent commit.
     *
     * <p>NOT_SUPPORTED suspends any ambient transaction from the scheduler so no
     * DB connection is held during gateway calls in Phase B of each renewal.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void processAllDueRenewals() {
        Timer.Sample batchTimer = Timer.start(meterRegistry);
        LocalDateTime now = LocalDateTime.now();
        long afterId = 0L;
        int total = 0;

        while (true) {
            final long cursor = afterId;
            List<Subscription> page = subscriptionRepository.findDueForRenewalAfterId(
                    now, cursor, PageRequest.of(0, RENEWAL_CURSOR_BATCH));
            if (page.isEmpty()) {
                break;
            }
            for (Subscription sub : page) {
                try {
                    processRenewal(sub.getId());
                    total++;
                } catch (Exception e) {
                    log.error("Renewal failed for sub {}: {}", sub.getId(), e.getMessage(), e);
                    meterRegistry.counter("scheduler.renewal.item.error").increment();
                }
            }
            afterId = page.get(page.size() - 1).getId();
            if (page.size() < RENEWAL_CURSOR_BATCH) {
                break;
            }
        }
        batchTimer.stop(meterRegistry.timer("scheduler.batch.duration", "scheduler", "subscription-renewal"));
        meterRegistry.counter("scheduler.batch.items", "scheduler", "subscription-renewal")
                .increment(total);
        if (total > 0) {
            log.info("Renewal cursor batch complete: {} subscription(s) processed", total);
        }
    }

    // -------------------------------------------------------------------------
    // Core renewal logic
    // -------------------------------------------------------------------------

    // NOT_SUPPORTED suspends the scheduler's ambient transaction so no JDBC
    // connection is held during the gateway call in Phase B.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void processRenewal(Long subscriptionId) {
        TransactionTemplate txA = new TransactionTemplate(transactionManager);
        PhaseAOutcome ctx = txA.execute(status -> runPhaseA(subscriptionId));
        if (ctx == null) {
            return;
        }

        ChargeOutcome chargeOutcome = chargeWithGateway(subscriptionId, ctx.piId());

        TransactionTemplate txC = new TransactionTemplate(transactionManager);
        txC.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            txC.executeWithoutResult(status -> runPhaseC(ctx, subscriptionId, chargeOutcome));
        } catch (RuntimeException e) {
            if (chargeOutcome == ChargeOutcome.SUCCESS) {
                log.error("CRITICAL: Phase C failed after gateway SUCCESS — sub={} invoice={} pi={} — MANUAL INTERVENTION REQUIRED",
                        subscriptionId, ctx.invoiceId(), ctx.piId(), e);
                meterRegistry.counter("renewal.phase_c.failure",
                        "sub_id", subscriptionId.toString()).increment();
            }
            throw e;
        }

        meterRegistry.counter("renewal.completed",
                "outcome", chargeOutcome.name().toLowerCase()).increment();
    }

    // -------------------------------------------------------------------------
    // Phase A — load/validate/create invoice+PI; commits before returning
    // -------------------------------------------------------------------------

    private PhaseAOutcome runPhaseA(Long subscriptionId) {
        Subscription sub = subscriptionRepository.findById(subscriptionId)
                .orElseThrow(() -> new MembershipException(
                        "Subscription not found: " + subscriptionId,
                        "SUBSCRIPTION_NOT_FOUND",
                        HttpStatus.NOT_FOUND));

        if (sub.getStatus() != SubscriptionStatus.ACTIVE) {
            log.warn("Skipping renewal for sub {} — not ACTIVE ({})", subscriptionId, sub.getStatus());
            meterRegistry.counter("renewal.skipped", "reason", "not_active").increment();
            return null;
        }

        if (Boolean.TRUE.equals(sub.getCancelAtPeriodEnd())) {
            cancelAtPeriodEnd(sub);
            meterRegistry.counter("renewal.skipped", "reason", "cancel_at_period_end").increment();
            return null;
        }

        LocalDateTime periodStart = sub.getEndDate();
        LocalDateTime periodEnd   = periodStart.plusMonths(sub.getPlan().getDurationInMonths());

        InvoiceDTO invoice = invoiceService.createInvoiceForSubscription(
                sub.getUser().getId(), sub.getId(), sub.getPlan().getId(),
                periodStart, periodEnd);

        log.info("Renewal invoice {} created for sub {} — amount={} period=[{},{}]",
                invoice.getId(), sub.getId(), invoice.getTotalAmount(), periodStart, periodEnd);

        if (invoice.getTotalAmount().compareTo(BigDecimal.ZERO) <= 0) {
            invoiceService.onPaymentSucceeded(invoice.getId());
            advanceSubscriptionPeriod(sub.getId(), periodEnd);
            log.info("Renewal via full credit for sub {} → period extended to {}", sub.getId(), periodEnd);
            meterRegistry.counter("renewal.skipped", "reason", "credit_covered").increment();
            return null;
        }

        PaymentIntentDTO pi = paymentIntentService.createForInvoice(
                invoice.getId(), invoice.getTotalAmount(), invoice.getCurrency());

        return new PhaseAOutcome(invoice.getId(), pi.getId(), periodEnd);
    }

    // -------------------------------------------------------------------------
    // Phase B — gateway call; no DB connection held
    // -------------------------------------------------------------------------

    private ChargeOutcome chargeWithGateway(Long subscriptionId, Long piId) {
        try {
            ChargeOutcome outcome = paymentGatewayPort.charge(piId);
            log.info("Gateway charge for sub={} pi={} → {}", subscriptionId, piId, outcome);
            meterRegistry.counter("renewal.gateway.outcome",
                    "outcome", outcome.name().toLowerCase()).increment();
            return outcome;
        } catch (Exception e) {
            log.error("Gateway threw during charge for sub={} pi={} — treating as FAILED",
                    subscriptionId, piId, e);
            meterRegistry.counter("renewal.gateway.outcome", "outcome", "exception").increment();
            return ChargeOutcome.FAILED;
        }
    }

    // -------------------------------------------------------------------------
    // Phase C — persist outcome in an independent REQUIRES_NEW transaction
    // -------------------------------------------------------------------------

    private void runPhaseC(PhaseAOutcome ctx, Long subscriptionId, ChargeOutcome outcome) {
        if (outcome == ChargeOutcome.SUCCESS) {
            invoiceService.onPaymentSucceeded(ctx.invoiceId());
            advanceSubscriptionPeriod(subscriptionId, ctx.periodEnd());
            Subscription freshSub = subscriptionRepository.findById(subscriptionId).orElseThrow();
            recordHistory(freshSub, SubscriptionHistory.EventType.RENEWED, SubscriptionStatus.ACTIVE,
                    "Auto-renewal succeeded — period extended to " + ctx.periodEnd());
            log.info("Renewal succeeded for sub {} → period extended to {}", subscriptionId, ctx.periodEnd());
        } else {
            Subscription freshSub = subscriptionRepository.findById(subscriptionId).orElseThrow();
            freshSub.setStatus(SubscriptionStatus.PAST_DUE);
            freshSub.setGraceUntil(LocalDateTime.now().plusDays(7));
            subscriptionRepository.save(freshSub);
            scheduleDunning(subscriptionId, ctx.invoiceId(), LocalDateTime.now());
            log.warn("Renewal charge failed for sub {} → PAST_DUE, {} dunning attempts scheduled",
                    subscriptionId, DUNNING_OFFSETS.size());
        }
    }

    // -------------------------------------------------------------------------
    // Cancel-at-period-end
    // -------------------------------------------------------------------------

    @Transactional
    public void setCancelAtPeriodEnd(Long subscriptionId, boolean value) {
        Subscription sub = subscriptionRepository.findById(subscriptionId)
                .orElseThrow(() -> new MembershipException(
                        "Subscription not found: " + subscriptionId, "SUBSCRIPTION_NOT_FOUND"));
        sub.setCancelAtPeriodEnd(value);
        subscriptionRepository.save(sub);
        log.info("Sub {} cancelAtPeriodEnd={}", subscriptionId, value);
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private void cancelAtPeriodEnd(Subscription sub) {
        sub.setStatus(SubscriptionStatus.CANCELLED);
        sub.setCancelledAt(LocalDateTime.now());
        sub.setCancellationReason("cancel_at_period_end");
        sub.setCancelAtPeriodEnd(false);
        subscriptionRepository.save(sub);
        recordHistory(sub, SubscriptionHistory.EventType.CANCELLED, SubscriptionStatus.CANCELLED,
                "Cancel-at-period-end flag was set");
        log.info("Sub {} cancelled at period end", sub.getId());
    }

    private void advanceSubscriptionPeriod(Long subscriptionId, LocalDateTime periodEnd) {
        Subscription fresh = subscriptionRepository.findById(subscriptionId).orElseThrow();
        fresh.setEndDate(periodEnd);
        fresh.setNextRenewalAt(periodEnd);
        fresh.setNextBillingDate(periodEnd);
        fresh.setGraceUntil(null);
        subscriptionRepository.save(fresh);
    }

    private void scheduleDunning(Long subscriptionId, Long invoiceId, LocalDateTime failedAt) {
        List<DunningAttempt> attempts = new ArrayList<>();
        for (int i = 0; i < DUNNING_OFFSETS.size(); i++) {
            attempts.add(DunningAttempt.builder()
                    .subscriptionId(subscriptionId)
                    .invoiceId(invoiceId)
                    .attemptNumber(i + 1)
                    .scheduledAt(failedAt.plus(DUNNING_OFFSETS.get(i)))
                    .status(DunningAttempt.DunningStatus.SCHEDULED)
                    .build());
        }
        dunningAttemptRepository.saveAll(attempts);
    }

    private void recordHistory(Subscription sub,
                               SubscriptionHistory.EventType eventType,
                               SubscriptionStatus newStatus,
                               String reason) {
        historyRepository.save(SubscriptionHistory.builder()
                .subscription(sub)
                .eventType(eventType)
                .oldStatus(sub.getStatus())
                .newStatus(newStatus)
                .newPlanId(sub.getPlan() != null ? sub.getPlan().getId() : null)
                .reason(reason)
                .build());
    }
}
