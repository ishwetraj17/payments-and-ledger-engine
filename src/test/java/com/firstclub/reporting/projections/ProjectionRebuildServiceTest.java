package com.firstclub.reporting.projections;

import com.firstclub.billing.entity.Invoice;
import com.firstclub.billing.repository.InvoiceRepository;
import com.firstclub.events.entity.DomainEvent;
import com.firstclub.events.repository.DomainEventRepository;
import com.firstclub.events.service.DomainEventTypes;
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
import com.firstclub.reporting.projections.repository.CustomerBillingSummaryProjectionRepository;
import com.firstclub.reporting.projections.repository.CustomerPaymentSummaryProjectionRepository;
import com.firstclub.reporting.projections.repository.LedgerBalanceProjectionRepository;
import com.firstclub.reporting.projections.repository.MerchantDailyKpiProjectionRepository;
import com.firstclub.reporting.projections.repository.MerchantRevenueProjectionRepository;
import com.firstclub.reporting.projections.service.ProjectionRebuildService;
import com.firstclub.reporting.projections.service.ProjectionUpdateService;
import com.firstclub.subscription.entity.SubscriptionV2;
import com.firstclub.subscription.repository.SubscriptionV2Repository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link ProjectionRebuildService}.
 * No Spring context — pure Mockito.
 *
 * <p>Each rebuild now paginates via {@code findAll(Pageable)}.  Tests stub that
 * method to return a single page containing all test entities so they exercise
 * the full iteration path while remaining fast.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ProjectionRebuildService — Unit Tests")
class ProjectionRebuildServiceTest {

    // ── Domain-event based projections ───────────────────────────────────────
    @Mock private DomainEventRepository                      domainEventRepository;
    @Mock private CustomerBillingSummaryProjectionRepository billingSummaryRepo;
    @Mock private MerchantDailyKpiProjectionRepository       kpiRepo;
    @Mock private ProjectionUpdateService                    projectionUpdateService;

    // ── Ops projections ───────────────────────────────────────────────────────
    @Mock private SubscriptionV2Repository              subscriptionRepo;
    @Mock private InvoiceRepository                     invoiceRepo;
    @Mock private PaymentIntentV2Repository             intentRepo;
    @Mock private ReconReportRepository                 reconReportRepo;
    @Mock private SubscriptionStatusProjectionRepository subStatusRepo;
    @Mock private InvoiceSummaryProjectionRepository    invoiceSummaryRepo;
    @Mock private PaymentSummaryProjectionRepository    paymentSummaryRepo;
    @Mock private ReconDashboardProjectionRepository    reconDashboardRepo;
    @Mock private OpsProjectionUpdateService            opsProjectionUpdateService;

    // ── Phase 19 projections ──────────────────────────────────────────────────
    @Mock private CustomerPaymentSummaryProjectionRepository customerPaymentRepo;
    @Mock private LedgerBalanceProjectionRepository          ledgerBalanceRepo;
    @Mock private MerchantRevenueProjectionRepository        merchantRevenueRepo;

    @InjectMocks
    private ProjectionRebuildService service;

    // ── Helpers ───────────────────────────────────────────────────────────────

    private DomainEvent makeEvent(String type) {
        return DomainEvent.builder()
                .id(System.nanoTime())
                .eventType(type)
                .merchantId(1L)
                .payload("{\"customerId\": 10}")
                .createdAt(LocalDateTime.now())
                .build();
    }

    private <T> Page<T> singlePage(List<T> items) {
        return new PageImpl<>(items);
    }

    // ── rebuildCustomerBillingSummaryProjection ──────────────────────────────

    @Test
    @DisplayName("rebuildCustomerBilling — calls deleteAllInBatch then applies all events")
    void rebuildCustomerBilling_deletesAllAndReprocessesEvents() {
        List<DomainEvent> events = List.of(
                makeEvent(DomainEventTypes.INVOICE_CREATED),
                makeEvent(DomainEventTypes.PAYMENT_SUCCEEDED)
        );
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(events));
        when(billingSummaryRepo.count()).thenReturn(1L);

        service.rebuildCustomerBillingSummaryProjection();

        InOrder order = inOrder(billingSummaryRepo, projectionUpdateService);
        order.verify(billingSummaryRepo).deleteAllInBatch();
        order.verify(projectionUpdateService, times(2))
                .applyEventToCustomerBillingProjection(any(DomainEvent.class));
    }

    @Test
    @DisplayName("rebuildCustomerBilling — returns correct stats")
    void rebuildCustomerBilling_returnsCorrectStats() {
        List<DomainEvent> events = List.of(
                makeEvent(DomainEventTypes.INVOICE_CREATED),
                makeEvent(DomainEventTypes.INVOICE_CREATED),
                makeEvent(DomainEventTypes.PAYMENT_SUCCEEDED)
        );
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(events));
        when(billingSummaryRepo.count()).thenReturn(2L);

        RebuildResponseDTO result = service.rebuildCustomerBillingSummaryProjection();

        assertThat(result.getProjectionName()).isEqualTo("customer_billing_summary");
        assertThat(result.getEventsProcessed()).isEqualTo(3);
        assertThat(result.getRecordsInProjection()).isEqualTo(2L);
        assertThat(result.getRebuiltAt()).isNotNull();
    }

    // ── rebuildMerchantDailyKpiProjection ─────────────────────────────────────

    @Test
    @DisplayName("rebuildMerchantDailyKpi — calls deleteAllInBatch then applies all events")
    void rebuildKpi_deletesAllAndReprocessesEvents() {
        List<DomainEvent> events = List.of(
                makeEvent(DomainEventTypes.PAYMENT_SUCCEEDED),
                makeEvent(DomainEventTypes.DISPUTE_OPENED)
        );
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(events));
        when(kpiRepo.count()).thenReturn(1L);

        service.rebuildMerchantDailyKpiProjection();

        InOrder order = inOrder(kpiRepo, projectionUpdateService);
        order.verify(kpiRepo).deleteAllInBatch();
        order.verify(projectionUpdateService, times(2))
                .applyEventToMerchantDailyKpi(any(DomainEvent.class));
    }

    @Test
    @DisplayName("rebuildMerchantDailyKpi — returns correct projection name and stats")
    void rebuildKpi_returnsCorrectStats() {
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(
                makeEvent(DomainEventTypes.INVOICE_CREATED))));
        when(kpiRepo.count()).thenReturn(1L);

        RebuildResponseDTO result = service.rebuildMerchantDailyKpiProjection();

        assertThat(result.getProjectionName()).isEqualTo("merchant_daily_kpi");
        assertThat(result.getEventsProcessed()).isEqualTo(1);
        assertThat(result.getRecordsInProjection()).isEqualTo(1L);
    }

    // ── rebuildSubscriptionStatusProjection ───────────────────────────────────

    @Test
    @DisplayName("rebuildSubscriptionStatus — calls deleteAllInBatch then upserts each subscription")
    void rebuildSubscriptionStatus_deletesAllAndUpserts() {
        SubscriptionV2 sub = SubscriptionV2.builder().id(1L).build();
        when(subscriptionRepo.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(sub)));
        when(subStatusRepo.count()).thenReturn(1L);

        service.rebuildSubscriptionStatusProjection();

        InOrder order = inOrder(subStatusRepo, opsProjectionUpdateService);
        order.verify(subStatusRepo).deleteAllInBatch();
        order.verify(opsProjectionUpdateService).upsertSubStatusFromSource(sub);
    }

    @Test
    @DisplayName("rebuildSubscriptionStatus — returns correct stats")
    void rebuildSubscriptionStatus_returnsCorrectStats() {
        SubscriptionV2 sub1 = SubscriptionV2.builder().id(1L).build();
        SubscriptionV2 sub2 = SubscriptionV2.builder().id(2L).build();
        when(subscriptionRepo.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(sub1, sub2)));
        when(subStatusRepo.count()).thenReturn(2L);

        RebuildResponseDTO result = service.rebuildSubscriptionStatusProjection();

        assertThat(result.getProjectionName()).isEqualTo("subscription_status");
        assertThat(result.getEventsProcessed()).isEqualTo(2);
        assertThat(result.getRecordsInProjection()).isEqualTo(2L);
        assertThat(result.getRebuiltAt()).isNotNull();
    }

    // ── rebuildInvoiceSummaryProjection ───────────────────────────────────────

    @Test
    @DisplayName("rebuildInvoiceSummary — calls deleteAllInBatch then upserts each invoice")
    void rebuildInvoiceSummary_deletesAllAndUpserts() {
        Invoice inv = Invoice.builder().id(99L).merchantId(10L).build();
        when(invoiceRepo.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(inv)));
        when(invoiceSummaryRepo.count()).thenReturn(1L);

        service.rebuildInvoiceSummaryProjection();

        InOrder order = inOrder(invoiceSummaryRepo, opsProjectionUpdateService);
        order.verify(invoiceSummaryRepo).deleteAllInBatch();
        order.verify(opsProjectionUpdateService).upsertInvoiceSummaryFromSource(inv);
    }

    @Test
    @DisplayName("rebuildInvoiceSummary — returns correct stats")
    void rebuildInvoiceSummary_returnsCorrectStats() {
        Invoice inv = Invoice.builder().id(99L).merchantId(10L).build();
        when(invoiceRepo.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(inv)));
        when(invoiceSummaryRepo.count()).thenReturn(1L);

        RebuildResponseDTO result = service.rebuildInvoiceSummaryProjection();

        assertThat(result.getProjectionName()).isEqualTo("invoice_summary");
        assertThat(result.getEventsProcessed()).isEqualTo(1);
        assertThat(result.getRecordsInProjection()).isEqualTo(1L);
        assertThat(result.getRebuiltAt()).isNotNull();
    }

    // ── rebuildPaymentSummaryProjection ───────────────────────────────────────

    @Test
    @DisplayName("rebuildPaymentSummary — calls deleteAllInBatch then upserts each intent")
    void rebuildPaymentSummary_deletesAllAndUpserts() {
        PaymentIntentV2 intent = PaymentIntentV2.builder().id(7L).build();
        when(intentRepo.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(intent)));
        when(paymentSummaryRepo.count()).thenReturn(1L);

        service.rebuildPaymentSummaryProjection();

        InOrder order = inOrder(paymentSummaryRepo, opsProjectionUpdateService);
        order.verify(paymentSummaryRepo).deleteAllInBatch();
        order.verify(opsProjectionUpdateService).upsertPaymentSummaryFromSource(intent);
    }

    @Test
    @DisplayName("rebuildPaymentSummary — returns correct stats")
    void rebuildPaymentSummary_returnsCorrectStats() {
        PaymentIntentV2 intent = PaymentIntentV2.builder().id(7L).build();
        when(intentRepo.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(intent)));
        when(paymentSummaryRepo.count()).thenReturn(1L);

        RebuildResponseDTO result = service.rebuildPaymentSummaryProjection();

        assertThat(result.getProjectionName()).isEqualTo("payment_summary");
        assertThat(result.getEventsProcessed()).isEqualTo(1);
        assertThat(result.getRecordsInProjection()).isEqualTo(1L);
        assertThat(result.getRebuiltAt()).isNotNull();
    }

    // ── rebuildReconDashboardProjection ───────────────────────────────────────

    @Test
    @DisplayName("rebuildReconDashboard — calls deleteAllInBatch then upserts per report date")
    void rebuildReconDashboard_deletesAllAndUpserts() {
        LocalDate date = LocalDate.of(2025, 1, 15);
        ReconReport report = ReconReport.builder().id(3L).reportDate(date).build();
        when(reconReportRepo.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(report)));
        when(reconDashboardRepo.count()).thenReturn(1L);

        service.rebuildReconDashboardProjection();

        InOrder order = inOrder(reconDashboardRepo, opsProjectionUpdateService);
        order.verify(reconDashboardRepo).deleteAllInBatch();
        order.verify(opsProjectionUpdateService).upsertReconDashboardProjection(date);
    }

    @Test
    @DisplayName("rebuildReconDashboard — returns correct stats")
    void rebuildReconDashboard_returnsCorrectStats() {
        LocalDate date = LocalDate.of(2025, 1, 15);
        ReconReport report = ReconReport.builder().id(3L).reportDate(date).build();
        when(reconReportRepo.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(report)));
        when(reconDashboardRepo.count()).thenReturn(1L);

        RebuildResponseDTO result = service.rebuildReconDashboardProjection();

        assertThat(result.getProjectionName()).isEqualTo("recon_dashboard");
        assertThat(result.getEventsProcessed()).isEqualTo(1);
        assertThat(result.getRecordsInProjection()).isEqualTo(1L);
        assertThat(result.getRebuiltAt()).isNotNull();
    }

    // ── rebuildCustomerPaymentSummaryProjection ───────────────────────────────

    @Test
    @DisplayName("rebuildCustomerPaymentSummary — calls deleteAllInBatch then applies all events")
    void rebuildCustomerPaymentSummary_deletesAllAndReprocessesEvents() {
        List<DomainEvent> events = List.of(
                makeEvent(DomainEventTypes.PAYMENT_SUCCEEDED),
                makeEvent(DomainEventTypes.REFUND_ISSUED)
        );
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(events));
        when(customerPaymentRepo.count()).thenReturn(1L);

        service.rebuildCustomerPaymentSummaryProjection();

        InOrder order = inOrder(customerPaymentRepo, projectionUpdateService);
        order.verify(customerPaymentRepo).deleteAllInBatch();
        order.verify(projectionUpdateService, times(2))
                .applyEventToCustomerPaymentSummary(any(DomainEvent.class));
    }

    @Test
    @DisplayName("rebuildCustomerPaymentSummary — returns correct stats")
    void rebuildCustomerPaymentSummary_returnsCorrectStats() {
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(
                makeEvent(DomainEventTypes.PAYMENT_SUCCEEDED))));
        when(customerPaymentRepo.count()).thenReturn(1L);

        RebuildResponseDTO result = service.rebuildCustomerPaymentSummaryProjection();

        assertThat(result.getProjectionName()).isEqualTo("customer_payment_summary");
        assertThat(result.getEventsProcessed()).isEqualTo(1);
        assertThat(result.getRecordsInProjection()).isEqualTo(1L);
        assertThat(result.getRebuiltAt()).isNotNull();
    }

    // ── rebuildLedgerBalanceProjection ────────────────────────────────────────

    @Test
    @DisplayName("rebuildLedgerBalance — calls deleteAllInBatch then applies all events")
    void rebuildLedgerBalance_deletesAllAndReprocessesEvents() {
        List<DomainEvent> events = List.of(
                makeEvent(DomainEventTypes.PAYMENT_SUCCEEDED)
        );
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(events));
        when(ledgerBalanceRepo.count()).thenReturn(1L);

        service.rebuildLedgerBalanceProjection();

        InOrder order = inOrder(ledgerBalanceRepo, projectionUpdateService);
        order.verify(ledgerBalanceRepo).deleteAllInBatch();
        order.verify(projectionUpdateService).applyEventToLedgerBalance(any(DomainEvent.class));
    }

    @Test
    @DisplayName("rebuildLedgerBalance — returns correct stats")
    void rebuildLedgerBalance_returnsCorrectStats() {
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(
                makeEvent(DomainEventTypes.PAYMENT_SUCCEEDED))));
        when(ledgerBalanceRepo.count()).thenReturn(2L);

        RebuildResponseDTO result = service.rebuildLedgerBalanceProjection();

        assertThat(result.getProjectionName()).isEqualTo("ledger_balance");
        assertThat(result.getEventsProcessed()).isEqualTo(1);
        assertThat(result.getRecordsInProjection()).isEqualTo(2L);
        assertThat(result.getRebuiltAt()).isNotNull();
    }

    // ── rebuildMerchantRevenueProjection ──────────────────────────────────────

    @Test
    @DisplayName("rebuildMerchantRevenue — calls deleteAllInBatch then applies all events")
    void rebuildMerchantRevenue_deletesAllAndReprocessesEvents() {
        List<DomainEvent> events = List.of(
                makeEvent(DomainEventTypes.PAYMENT_SUCCEEDED),
                makeEvent(DomainEventTypes.REFUND_ISSUED)
        );
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(events));
        when(merchantRevenueRepo.count()).thenReturn(1L);

        service.rebuildMerchantRevenueProjection();

        InOrder order = inOrder(merchantRevenueRepo, projectionUpdateService);
        order.verify(merchantRevenueRepo).deleteAllInBatch();
        order.verify(projectionUpdateService, times(2))
                .applyEventToMerchantRevenue(any(DomainEvent.class));
    }

    @Test
    @DisplayName("rebuildMerchantRevenue — returns correct stats")
    void rebuildMerchantRevenue_returnsCorrectStats() {
        when(domainEventRepository.findAll(any(Pageable.class))).thenReturn(singlePage(List.of(
                makeEvent(DomainEventTypes.INVOICE_CREATED))));
        when(merchantRevenueRepo.count()).thenReturn(3L);

        RebuildResponseDTO result = service.rebuildMerchantRevenueProjection();

        assertThat(result.getProjectionName()).isEqualTo("merchant_revenue");
        assertThat(result.getEventsProcessed()).isEqualTo(1);
        assertThat(result.getRecordsInProjection()).isEqualTo(3L);
        assertThat(result.getRebuiltAt()).isNotNull();
    }

    // ── SUPPORTED_PROJECTIONS constant ───────────────────────────────────────

    @Test
    @DisplayName("SUPPORTED_PROJECTIONS contains expected names")
    void supportedProjectionsContainsExpectedNames() {
        assertThat(ProjectionRebuildService.SUPPORTED_PROJECTIONS)
                .containsExactlyInAnyOrder(
                        "customer_billing_summary", "merchant_daily_kpi",
                        "subscription_status", "invoice_summary",
                        "payment_summary", "recon_dashboard",
                        "customer_payment_summary", "ledger_balance", "merchant_revenue");
    }
}
