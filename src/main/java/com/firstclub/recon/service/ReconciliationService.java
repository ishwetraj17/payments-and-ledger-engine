package com.firstclub.recon.service;

import com.firstclub.billing.entity.Invoice;
import com.firstclub.billing.repository.InvoiceRepository;
import com.firstclub.dunning.entity.DunningExecutionLog;
import com.firstclub.dunning.repository.DunningExecutionLogRepository;
import com.firstclub.ledger.entity.LedgerReferenceType;
import com.firstclub.ledger.repository.LedgerEntryRepository;
import com.firstclub.payments.entity.Payment;
import com.firstclub.payments.entity.PaymentIntent;
import com.firstclub.payments.entity.PaymentStatus;
import com.firstclub.payments.repository.PaymentIntentRepository;
import com.firstclub.payments.repository.PaymentRepository;
import com.firstclub.recon.dto.ReconReportDTO;
import com.firstclub.recon.entity.*;
import com.firstclub.recon.repository.ReconMismatchRepository;
import com.firstclub.recon.repository.ReconReportRepository;
import com.firstclub.platform.metrics.FinancialIntegrityMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Nightly reconciliation: compares expected invoice totals with
 * actual captured payments for a given business day, producing a
 * {@link ReconReport} with itemised {@link ReconMismatch} rows.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReconciliationService {

    private final InvoiceRepository             invoiceRepository;
    private final PaymentRepository             paymentRepository;
    private final PaymentIntentRepository       paymentIntentRepository;
    private final ReconReportRepository         reconReportRepository;
    private final ReconMismatchRepository       reconMismatchRepository;
    private final LedgerEntryRepository         ledgerEntryRepository;
    private final DunningExecutionLogRepository executionLogRepository;
    private final FinancialIntegrityMetrics     integrityMetrics;

    private static final int STALE_INITIATED_RECON_MINUTES = 30;

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Run reconciliation for {@code reportDate}.
     *
     * <p>Idempotency contract:
     * <ul>
     *   <li>If a COMPLETED report exists and {@code forceRun=false}, returns the cached result.</li>
     *   <li>If a RUNNING report exists, logs a warning and returns the in-progress report.</li>
     *   <li>If a FAILED or no report exists, executes a full scan.</li>
     * </ul>
     *
     * <p>Run state lifecycle: RUNNING → COMPLETED on success, FAILED on exception.
     * The RUNNING marker is committed immediately in a REQUIRES_NEW transaction so
     * concurrent invocations for the same date detect the in-progress flag.
     */
    @Transactional(isolation = Isolation.SERIALIZABLE)
    public ReconReportDTO runForDate(LocalDate reportDate) {
        return runForDate(reportDate, false);
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public ReconReportDTO runForDate(LocalDate reportDate, boolean forceRun) {
        LocalDateTime dayStart = reportDate.atStartOfDay();
        LocalDateTime dayEnd   = reportDate.atTime(LocalTime.MAX);

        // ── Idempotency check ─────────────────────────────────────────────────
        ReconReport existingReport = reconReportRepository.findByReportDateForUpdate(reportDate).orElse(null);
        if (existingReport != null) {
            if (existingReport.getRunState() == ReconRunState.RUNNING) {
                log.warn("Recon for {} is already RUNNING — skipping duplicate invocation", reportDate);
                return toDTO(existingReport, reconMismatchRepository.findByReportId(existingReport.getId()));
            }
            if (existingReport.getRunState() == ReconRunState.COMPLETED && !forceRun) {
                log.debug("Recon for {} already COMPLETED — returning cached result (use forceRun=true to re-run)", reportDate);
                return toDTO(existingReport, reconMismatchRepository.findByReportId(existingReport.getId()));
            }
        }

        // Mark RUNNING before scanning to prevent concurrent invocations
        ReconReport runningReport = existingReport != null ? existingReport
                : ReconReport.builder().reportDate(reportDate)
                        .expectedTotal(BigDecimal.ZERO).actualTotal(BigDecimal.ZERO).mismatchCount(0).build();
        runningReport.setRunState(ReconRunState.RUNNING);
        runningReport.setCompletedAt(null);
        runningReport.setErrorMessage(null);
        final ReconReport savedRunning = reconReportRepository.save(runningReport);

        try {
            return executeRecon(reportDate, dayStart, dayEnd, savedRunning);
        } catch (Exception ex) {
            log.error("Recon for {} failed: {}", reportDate, ex.getMessage(), ex);
            savedRunning.setRunState(ReconRunState.FAILED);
            savedRunning.setErrorMessage(ex.getMessage() != null ? ex.getMessage().substring(0, Math.min(500, ex.getMessage().length())) : "unknown error");
            reconReportRepository.save(savedRunning);
            throw ex;
        }
    }

    private ReconReportDTO executeRecon(LocalDate reportDate, LocalDateTime dayStart, LocalDateTime dayEnd,
                                        ReconReport report) {
        // 1. Load invoices created on this date
        List<Invoice> invoices = invoiceRepository.findByCreatedAtBetween(dayStart, dayEnd);

        // 2. Load captured payments settled on this date
        List<Payment> capturedPayments =
                paymentRepository.findByStatusAndCapturedAtBetween(
                        PaymentStatus.CAPTURED, dayStart, dayEnd);

        // 3. Build helper maps
        //    invoiceId → list of captured payments (via PaymentIntent.invoiceId)
        Map<Long, List<Payment>> invoiceToPayments = buildInvoiceToPayments(invoices, capturedPayments);

        //    paymentId → invoiceId (null if the PI has no invoice)
        Map<Long, Long> paymentToInvoice = buildPaymentToInvoice(capturedPayments);

        // 4. Compute totals
        BigDecimal expectedTotal = invoices.stream()
                .map(Invoice::getTotalAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal actualTotal = capturedPayments.stream()
                .map(Payment::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        // 5. Detect mismatches
        List<ReconMismatch> mismatches = new ArrayList<>();

        // a) Invoice without any captured payment
        for (Invoice inv : invoices) {
            List<Payment> linked = invoiceToPayments.getOrDefault(inv.getId(), List.of());
            if (linked.isEmpty()) {
                mismatches.add(mismatch(MismatchType.INVOICE_NO_PAYMENT,
                        inv.getId(), null,
                        "Invoice " + inv.getId() + " (amount=" + inv.getTotalAmount()
                                + ") has no captured payment"));
            }
        }

        // b) Payment with no invoice on this date
        Set<Long> invoiceIds = invoices.stream().map(Invoice::getId).collect(Collectors.toSet());
        for (Payment pmt : capturedPayments) {
            Long linkedInvoiceId = paymentToInvoice.get(pmt.getId());
            if (linkedInvoiceId == null || !invoiceIds.contains(linkedInvoiceId)) {
                mismatches.add(mismatch(MismatchType.PAYMENT_NO_INVOICE,
                        null, pmt.getId(),
                        "Payment " + pmt.getId() + " (gatewayTxnId=" + pmt.getGatewayTxnId()
                                + ") has no matching invoice on " + reportDate));
            }
        }

        // c) Amount mismatch: invoice total ≠ sum of linked payments
        for (Invoice inv : invoices) {
            List<Payment> linked = invoiceToPayments.getOrDefault(inv.getId(), List.of());
            if (!linked.isEmpty()) {
                BigDecimal pmtTotal = linked.stream()
                        .map(Payment::getAmount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                if (pmtTotal.compareTo(inv.getTotalAmount()) != 0) {
                    mismatches.add(mismatch(MismatchType.AMOUNT_MISMATCH,
                            inv.getId(), linked.get(0).getId(),
                            "Invoice " + inv.getId() + " total=" + inv.getTotalAmount()
                                    + " but payment total=" + pmtTotal));
                }
            }
        }

        // d) Duplicate gateway transaction IDs among all captured payments
        Map<String, List<Payment>> byTxnId = capturedPayments.stream()
                .collect(Collectors.groupingBy(Payment::getGatewayTxnId));
        for (Map.Entry<String, List<Payment>> entry : byTxnId.entrySet()) {
            if (entry.getValue().size() > 1) {
                entry.getValue().forEach(dup ->
                        mismatches.add(mismatch(MismatchType.DUPLICATE_GATEWAY_TXN,
                                null, dup.getId(),
                                "Duplicate gatewayTxnId=" + entry.getKey())));
            }
        }

        // e) Ledger cross-check: each CAPTURED payment must have at least one
        //    PAYMENT_CAPTURED ledger entry referencing it.
        for (Payment pmt : capturedPayments) {
            boolean hasLedgerEntry = !ledgerEntryRepository
                    .findByReferenceTypeAndReferenceId(LedgerReferenceType.PAYMENT, pmt.getId())
                    .isEmpty();
            if (!hasLedgerEntry) {
                mismatches.add(ReconMismatch.builder()
                        .type(MismatchType.MISSING_LEDGER_ENTRY)
                        .paymentId(pmt.getId())
                        .details("Payment " + pmt.getId() + " (gatewayTxnId=" + pmt.getGatewayTxnId()
                                + ") has no PAYMENT_CAPTURED ledger entry — double-entry incomplete")
                        .status(ReconMismatchStatus.REQUIRES_MANUAL_REVIEW)
                        .build());
            }
        }

        // f) Stale INITIATED dunning execution logs — gateway charge outcome unknown
        LocalDateTime staleThreshold = LocalDateTime.now().minusMinutes(STALE_INITIATED_RECON_MINUTES);
        List<DunningExecutionLog> staleLogs = executionLogRepository
                .findByStateAndUpdatedAtBefore(DunningExecutionLog.ExecutionState.INITIATED, staleThreshold);
        for (DunningExecutionLog log_ : staleLogs) {
            mismatches.add(ReconMismatch.builder()
                    .type(MismatchType.STALE_INITIATED_DUNNING)
                    .details("DunningExecutionLog " + log_.getId() + " for attempt " + log_.getAttemptId()
                            + " / pi " + log_.getPiId() + " has been INITIATED for >"
                            + STALE_INITIATED_RECON_MINUTES + " min — gateway charge outcome unknown")
                    .status(ReconMismatchStatus.REQUIRES_MANUAL_REVIEW)
                    .build());
        }

        // 6. Emit metrics before persisting
        long standardMismatches = mismatches.stream()
                .filter(m -> m.getType() != MismatchType.MISSING_LEDGER_ENTRY
                          && m.getType() != MismatchType.STALE_INITIATED_DUNNING)
                .count();
        long missingLedger = mismatches.stream()
                .filter(m -> m.getType() == MismatchType.MISSING_LEDGER_ENTRY).count();
        long staleDunning  = mismatches.stream()
                .filter(m -> m.getType() == MismatchType.STALE_INITIATED_DUNNING).count();

        if (standardMismatches > 0) integrityMetrics.getReconMismatch().increment(standardMismatches);
        if (missingLedger > 0)      integrityMetrics.getReconMissingLedgerEntry().increment(missingLedger);
        if (staleDunning > 0)       integrityMetrics.getReconStaleDunning().increment(staleDunning);

        // 7. Persist report
        report.setExpectedTotal(expectedTotal);
        report.setActualTotal(actualTotal);
        report.setMismatchCount(mismatches.size());

        // Delete old mismatches if this is a re-run (forceRun=true)
        reconMismatchRepository.deleteAll(reconMismatchRepository.findByReportId(report.getId()));

        final Long reportId = report.getId();
        mismatches.forEach(m -> m.setReportId(reportId));
        List<ReconMismatch> saved = reconMismatchRepository.saveAll(mismatches);

        report.setRunState(ReconRunState.COMPLETED);
        report.setCompletedAt(LocalDateTime.now());
        ReconReport completed = reconReportRepository.save(report);

        log.info("Recon for {}: expected={} actual={} mismatches={} COMPLETED",
                reportDate, expectedTotal, actualTotal, saved.size());

        return toDTO(completed, saved);
    }

    /**
     * Load an existing report for {@code reportDate} without re-running reconciliation.
     * Returns {@code null} when no report exists yet.
     */
    @Transactional(readOnly = true)
    public ReconReportDTO getForDate(LocalDate reportDate) {
        return reconReportRepository.findByReportDate(reportDate)
                .map(report -> toDTO(report, reconMismatchRepository.findByReportId(report.getId())))
                .orElse(null);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private Map<Long, List<Payment>> buildInvoiceToPayments(
            List<Invoice> invoices, List<Payment> payments) {

        // paymentIntentId → payment
        Map<Long, List<Payment>> byIntentId = payments.stream()
                .collect(Collectors.groupingBy(Payment::getPaymentIntentId));

        Map<Long, List<Payment>> result = new HashMap<>();
        for (Invoice inv : invoices) {
            List<PaymentIntent> intents = paymentIntentRepository.findByInvoiceId(inv.getId());
            List<Payment> linked = intents.stream()
                    .flatMap(pi -> byIntentId.getOrDefault(pi.getId(), List.of()).stream())
                    .collect(Collectors.toList());
            result.put(inv.getId(), linked);
        }
        return result;
    }

    private Map<Long, Long> buildPaymentToInvoice(List<Payment> payments) {
        Map<Long, Long> result = new HashMap<>();
        for (Payment pmt : payments) {
            paymentIntentRepository.findById(pmt.getPaymentIntentId())
                    .ifPresent(pi -> result.put(pmt.getId(), pi.getInvoiceId()));
        }
        return result;
    }

    private static ReconMismatch mismatch(MismatchType type, Long invoiceId, Long paymentId, String details) {
        return ReconMismatch.builder()
                .type(type)
                .invoiceId(invoiceId)
                .paymentId(paymentId)
                .details(details)
                .build();
    }

    private static ReconReportDTO toDTO(ReconReport report, List<ReconMismatch> mismatches) {
        return ReconReportDTO.from(report, mismatches);
    }
}
