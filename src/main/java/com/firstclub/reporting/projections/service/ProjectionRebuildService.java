package com.firstclub.reporting.projections.service;

import com.firstclub.billing.entity.Invoice;
import com.firstclub.billing.repository.InvoiceRepository;
import com.firstclub.events.entity.DomainEvent;
import com.firstclub.events.repository.DomainEventRepository;
import com.firstclub.payments.entity.PaymentIntentV2;
import com.firstclub.payments.repository.PaymentIntentV2Repository;
import com.firstclub.recon.entity.ReconReport;
import com.firstclub.recon.repository.ReconReportRepository;
import com.firstclub.reporting.ops.repository.InvoiceSummaryProjectionRepository;
import com.firstclub.reporting.ops.repository.PaymentSummaryProjectionRepository;
import com.firstclub.reporting.ops.repository.ReconDashboardProjectionRepository;
import com.firstclub.reporting.ops.repository.SubscriptionStatusProjectionRepository;
import com.firstclub.reporting.ops.service.OpsProjectionUpdateService;
import com.firstclub.reporting.projections.dto.RebuildResponseDTO;
import com.firstclub.reporting.projections.repository.CustomerPaymentSummaryProjectionRepository;
import com.firstclub.reporting.projections.repository.LedgerBalanceProjectionRepository;
import com.firstclub.reporting.projections.repository.MerchantRevenueProjectionRepository;
import com.firstclub.reporting.projections.repository.CustomerBillingSummaryProjectionRepository;
import com.firstclub.reporting.projections.repository.MerchantDailyKpiProjectionRepository;
import com.firstclub.subscription.entity.SubscriptionV2;
import com.firstclub.subscription.repository.SubscriptionV2Repository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Set;

/**
 * Rebuilds a named projection from scratch by replaying all domain events or
 * reprocessing source entities.
 *
 * <p>Each rebuild is destructive: all existing rows in the target table are
 * deleted before re-processing.  The delete and each item-level upsert each
 * run in their own short, independent transaction — there is intentionally no
 * outer transaction spanning the full rebuild.  This means:
 * <ul>
 *   <li>No single JDBC connection is held for the duration of a large scan.</li>
 *   <li>The Hibernate session is cleared between pages, keeping heap usage bounded.</li>
 *   <li>If the rebuild is interrupted mid-run the projection table holds partial
 *       data; the operation is designed to be re-run idempotently.</li>
 * </ul>
 *
 * <p>Supported projection names are exposed via {@link #SUPPORTED_PROJECTIONS}
 * so that callers (e.g. the admin controller) can validate input before calling.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectionRebuildService {

    public static final Set<String> SUPPORTED_PROJECTIONS = Set.of(
            "customer_billing_summary",
            "merchant_daily_kpi",
            "subscription_status",
            "invoice_summary",
            "payment_summary",
            "recon_dashboard",
            "customer_payment_summary",
            "ledger_balance",
            "merchant_revenue"
    );

    /** Rows fetched per page during a rebuild scan. */
    private static final int REBUILD_PAGE_SIZE = 500;

    private final DomainEventRepository                       domainEventRepository;
    private final CustomerBillingSummaryProjectionRepository  billingSummaryRepo;
    private final MerchantDailyKpiProjectionRepository        kpiRepo;
    private final ProjectionUpdateService                     projectionUpdateService;

    private final SubscriptionV2Repository              subscriptionRepo;
    private final InvoiceRepository                     invoiceRepo;
    private final PaymentIntentV2Repository             intentRepo;
    private final ReconReportRepository                 reconReportRepo;
    private final SubscriptionStatusProjectionRepository subStatusRepo;
    private final InvoiceSummaryProjectionRepository    invoiceSummaryRepo;
    private final PaymentSummaryProjectionRepository    paymentSummaryRepo;
    private final ReconDashboardProjectionRepository    reconDashboardRepo;
    private final OpsProjectionUpdateService            opsProjectionUpdateService;
    private final CustomerPaymentSummaryProjectionRepository customerPaymentRepo;
    private final LedgerBalanceProjectionRepository          ledgerBalanceRepo;
    private final MerchantRevenueProjectionRepository        merchantRevenueRepo;

    /**
     * Truncate and rebuild the {@code customer_billing_summary_projection} table.
     *
     * @return stats describing the outcome of the rebuild
     */
    public RebuildResponseDTO rebuildCustomerBillingSummaryProjection() {
        log.info("Starting rebuild of customer_billing_summary_projection");
        billingSummaryRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<DomainEvent> chunk;
        do {
            chunk = domainEventRepository.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (DomainEvent event : chunk.getContent()) {
                projectionUpdateService.applyEventToCustomerBillingProjection(event);
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = billingSummaryRepo.count();
        log.info("customer_billing_summary_projection rebuild complete: {} events processed, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("customer_billing_summary")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }

    /**
     * Truncate and rebuild the {@code merchant_daily_kpis_projection} table.
     *
     * @return stats describing the outcome of the rebuild
     */
    public RebuildResponseDTO rebuildMerchantDailyKpiProjection() {
        log.info("Starting rebuild of merchant_daily_kpis_projection");
        kpiRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<DomainEvent> chunk;
        do {
            chunk = domainEventRepository.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (DomainEvent event : chunk.getContent()) {
                projectionUpdateService.applyEventToMerchantDailyKpi(event);
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = kpiRepo.count();
        log.info("merchant_daily_kpis_projection rebuild complete: {} events processed, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("merchant_daily_kpi")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }

    // ── Ops projections ───────────────────────────────────────────────────

    /**
     * Truncate and rebuild the {@code subscription_status_projection} table
     * directly from source SubscriptionV2 rows (no event replay needed).
     */
    public RebuildResponseDTO rebuildSubscriptionStatusProjection() {
        log.info("Starting rebuild of subscription_status_projection");
        subStatusRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<SubscriptionV2> chunk;
        do {
            chunk = subscriptionRepo.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (SubscriptionV2 sub : chunk.getContent()) {
                opsProjectionUpdateService.upsertSubStatusFromSource(sub);
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = subStatusRepo.count();
        log.info("subscription_status_projection rebuild complete: {} sources, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("subscription_status")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }

    /**
     * Truncate and rebuild the {@code invoice_summary_projection} table
     * directly from source Invoice rows.
     */
    public RebuildResponseDTO rebuildInvoiceSummaryProjection() {
        log.info("Starting rebuild of invoice_summary_projection");
        invoiceSummaryRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<Invoice> chunk;
        do {
            chunk = invoiceRepo.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (Invoice invoice : chunk.getContent()) {
                opsProjectionUpdateService.upsertInvoiceSummaryFromSource(invoice);
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = invoiceSummaryRepo.count();
        log.info("invoice_summary_projection rebuild complete: {} sources, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("invoice_summary")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }

    /**
     * Truncate and rebuild the {@code payment_summary_projection} table
     * directly from source PaymentIntentV2 rows.
     */
    public RebuildResponseDTO rebuildPaymentSummaryProjection() {
        log.info("Starting rebuild of payment_summary_projection");
        paymentSummaryRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<PaymentIntentV2> chunk;
        do {
            chunk = intentRepo.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (PaymentIntentV2 intent : chunk.getContent()) {
                opsProjectionUpdateService.upsertPaymentSummaryFromSource(intent);
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = paymentSummaryRepo.count();
        log.info("payment_summary_projection rebuild complete: {} sources, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("payment_summary")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }

    /**
     * Truncate and rebuild the {@code recon_dashboard_projection} table
     * from all existing ReconReport rows.
     */
    public RebuildResponseDTO rebuildReconDashboardProjection() {
        log.info("Starting rebuild of recon_dashboard_projection");
        reconDashboardRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<ReconReport> chunk;
        do {
            chunk = reconReportRepo.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (ReconReport r : chunk.getContent()) {
                opsProjectionUpdateService.upsertReconDashboardProjection(r.getReportDate());
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = reconDashboardRepo.count();
        log.info("recon_dashboard_projection rebuild complete: {} sources, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("recon_dashboard")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }

    // ── Phase 19 projections ──────────────────────────────────────────────────

    /**
     * Truncate and rebuild the {@code customer_payment_summary_projection}
     * table by replaying all domain events.
     */
    public RebuildResponseDTO rebuildCustomerPaymentSummaryProjection() {
        log.info("Starting rebuild of customer_payment_summary_projection");
        customerPaymentRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<DomainEvent> chunk;
        do {
            chunk = domainEventRepository.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (DomainEvent event : chunk.getContent()) {
                projectionUpdateService.applyEventToCustomerPaymentSummary(event);
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = customerPaymentRepo.count();
        log.info("customer_payment_summary_projection rebuild complete: {} events, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("customer_payment_summary")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }

    /**
     * Truncate and rebuild the {@code ledger_balance_projection}
     * table by replaying all domain events.
     */
    public RebuildResponseDTO rebuildLedgerBalanceProjection() {
        log.info("Starting rebuild of ledger_balance_projection");
        ledgerBalanceRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<DomainEvent> chunk;
        do {
            chunk = domainEventRepository.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (DomainEvent event : chunk.getContent()) {
                projectionUpdateService.applyEventToLedgerBalance(event);
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = ledgerBalanceRepo.count();
        log.info("ledger_balance_projection rebuild complete: {} events, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("ledger_balance")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }

    /**
     * Truncate and rebuild the {@code merchant_revenue_projection}
     * table by replaying all domain events.
     */
    public RebuildResponseDTO rebuildMerchantRevenueProjection() {
        log.info("Starting rebuild of merchant_revenue_projection");
        merchantRevenueRepo.deleteAllInBatch();

        int totalProcessed = 0;
        int page = 0;
        Page<DomainEvent> chunk;
        do {
            chunk = domainEventRepository.findAll(
                    PageRequest.of(page, REBUILD_PAGE_SIZE, Sort.by("id")));
            for (DomainEvent event : chunk.getContent()) {
                projectionUpdateService.applyEventToMerchantRevenue(event);
            }
            totalProcessed += chunk.getNumberOfElements();
            page++;
        } while (chunk.hasNext());

        long records = merchantRevenueRepo.count();
        log.info("merchant_revenue_projection rebuild complete: {} events, {} records",
                totalProcessed, records);
        return RebuildResponseDTO.builder()
                .projectionName("merchant_revenue")
                .eventsProcessed(totalProcessed)
                .recordsInProjection(records)
                .rebuiltAt(LocalDateTime.now())
                .build();
    }
}
