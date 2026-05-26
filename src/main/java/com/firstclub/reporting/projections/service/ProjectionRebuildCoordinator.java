package com.firstclub.reporting.projections.service;

import com.firstclub.reporting.projections.entity.ProjectionRebuildExecution;
import com.firstclub.reporting.projections.repository.ProjectionRebuildExecutionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Orchestrates tracked, execution-recorded projection rebuilds.
 *
 * <p>Each rebuild is persisted as a {@link ProjectionRebuildExecution} row so that:
 * <ul>
 *   <li>Operators can poll status without coupling to a thread lifecycle.</li>
 *   <li>Concurrent rebuild requests for the same projection are rejected.</li>
 *   <li>Failed rebuilds leave a record with an error message for diagnosis.</li>
 * </ul>
 *
 * <p>The actual page-scan rebuild is delegated to the existing
 * {@link ProjectionRebuildService}. That service writes directly to the live table;
 * the {@link ShadowTableManager} DDL operations are available for future swap-based
 * migration paths.
 *
 * <h3>Async execution</h3>
 * {@link #startRebuild} returns the execution ID immediately and runs the rebuild
 * asynchronously on a worker thread via {@code @Async}.  Callers must poll
 * {@link #getExecution} to observe completion.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectionRebuildCoordinator {

    private static final String STATUS_PENDING  = "PENDING";
    private static final String STATUS_BUILDING = "BUILDING";
    private static final String STATUS_DONE     = "DONE";
    private static final String STATUS_FAILED   = "FAILED";

    private final ProjectionRebuildExecutionRepository executionRepo;
    private final ShadowTableManager                   shadowTableManager;
    private final ProjectionRebuildService             legacyRebuildService;
    private final MeterRegistry                        meterRegistry;

    /**
     * In-memory staleness guard: projection name → executionId of the active BUILDING run.
     * Authoritative check is always against the DB; this provides fast-path short-circuit.
     */
    private final ConcurrentMap<String, Long> activeRebuildMap = new ConcurrentHashMap<>();

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Initiates a tracked rebuild for {@code projectionName}.
     *
     * <p>Creates a {@link ProjectionRebuildExecution} in PENDING state, then
     * delegates to {@link #executeBuild} asynchronously.
     *
     * @param projectionName logical projection name (must be in
     *                       {@link ProjectionRebuildService#SUPPORTED_PROJECTIONS})
     * @return the newly created execution ID for status polling
     * @throws IllegalArgumentException if the projection name is not supported
     * @throws IllegalStateException    if a BUILDING execution already exists for this projection
     */
    @Transactional
    public Long startRebuild(String projectionName) {
        if (!ProjectionRebuildService.SUPPORTED_PROJECTIONS.contains(projectionName)) {
            throw new IllegalArgumentException(
                    "Unsupported projection: '" + projectionName + "'");
        }

        // Guard: reject concurrent rebuilds for the same projection
        Optional<ProjectionRebuildExecution> activeExecution =
                executionRepo.findFirstByProjectionNameAndStatusOrderByStartedAtDesc(
                        projectionName, STATUS_BUILDING);
        if (activeExecution.isPresent()) {
            throw new IllegalStateException(
                    "A rebuild is already BUILDING for projection '" + projectionName
                    + "' (executionId=" + activeExecution.get().getId() + ")");
        }

        String shadowTable = shadowTableManager.shadowTableName(projectionName);
        ProjectionRebuildExecution execution = ProjectionRebuildExecution.builder()
                .projectionName(projectionName)
                .status(STATUS_PENDING)
                .shadowTable(shadowTable)
                .build();
        ProjectionRebuildExecution saved = executionRepo.save(execution);
        Long executionId = saved.getId();

        meterRegistry.counter("projection.rebuild.started", "projection", projectionName).increment();
        log.info("ProjectionRebuildCoordinator: queued rebuild executionId={} projection={}",
                executionId, projectionName);

        // Kick off async build after the current transaction commits
        executeBuild(executionId, projectionName);

        return executionId;
    }

    /**
     * Returns the execution record for {@code executionId}.
     */
    @Transactional(readOnly = true)
    public Optional<ProjectionRebuildExecution> getExecution(Long executionId) {
        return executionRepo.findById(executionId);
    }

    /**
     * Returns all execution records for {@code projectionName}, newest first.
     */
    @Transactional(readOnly = true)
    public List<ProjectionRebuildExecution> listExecutions(String projectionName) {
        return executionRepo.findByProjectionNameOrderByStartedAtDesc(projectionName);
    }

    /**
     * Returns {@code true} if a BUILDING rebuild is currently active for
     * {@code projectionName}.  Used by API response filters to set staleness headers.
     */
    public boolean isRebuilding(String projectionName) {
        return activeRebuildMap.containsKey(projectionName);
    }

    /**
     * Requests cancellation of a rebuild execution.
     *
     * <p>Because the rebuild delegate ({@link ProjectionRebuildService}) runs as a
     * single synchronous scan, cancellation is <em>best-effort</em>: the execution is
     * immediately marked CANCELLED in the database and removed from the in-memory active
     * map, but the underlying DB scan thread may continue to completion before it
     * observes the flag.  Consumers should treat a CANCELLED execution's partial data
     * as unreliable and start a fresh rebuild.
     *
     * @param executionId the execution to cancel
     * @return {@code true} if the execution was found and marked CANCELLED;
     *         {@code false} if it was not active (already done/failed, or unknown)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean cancelRebuild(Long executionId) {
        return executionRepo.findById(executionId)
                .filter(exec -> STATUS_BUILDING.equals(exec.getStatus())
                             || STATUS_PENDING.equals(exec.getStatus()))
                .map(exec -> {
                    exec.setStatus("CANCELLED");
                    exec.setCompletedAt(java.time.LocalDateTime.now());
                    exec.setErrorMessage("Cancelled by operator");
                    executionRepo.save(exec);
                    activeRebuildMap.values().remove(executionId);
                    log.info("ProjectionRebuildCoordinator: execution {} CANCELLED", executionId);
                    meterRegistry.counter("projection.rebuild.completed",
                            "projection", exec.getProjectionName(), "outcome", "cancelled").increment();
                    return true;
                })
                .orElse(false);
    }

    // ── Internal async build ──────────────────────────────────────────────────

    /**
     * Performs the actual projection rebuild.
     *
     * <p>Runs outside any outer transaction ({@code NOT_SUPPORTED}) so that the
     * per-page transactions inside {@link ProjectionRebuildService} manage their
     * own connection lifecycle and don't hold a single connection for the full scan.
     *
     * <p>Lifecycle:
     * <ol>
     *   <li>Update execution → BUILDING</li>
     *   <li>Delegate to {@link ProjectionRebuildService} (page-scan, writes to live table)</li>
     *   <li>Update execution → DONE on success, or FAILED with error message</li>
     * </ol>
     */
    @Async
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void executeBuild(Long executionId, String projectionName) {
        activeRebuildMap.put(projectionName, executionId);
        try {
            markBuilding(executionId, projectionName);

            log.info("ProjectionRebuildCoordinator: starting rebuild executionId={} projection={}",
                    executionId, projectionName);

            switch (projectionName) {
                case "customer_billing_summary" ->
                        legacyRebuildService.rebuildCustomerBillingSummaryProjection();
                case "merchant_daily_kpi" ->
                        legacyRebuildService.rebuildMerchantDailyKpiProjection();
                case "subscription_status" ->
                        legacyRebuildService.rebuildSubscriptionStatusProjection();
                case "invoice_summary" ->
                        legacyRebuildService.rebuildInvoiceSummaryProjection();
                case "payment_summary" ->
                        legacyRebuildService.rebuildPaymentSummaryProjection();
                case "recon_dashboard" ->
                        legacyRebuildService.rebuildReconDashboardProjection();
                case "customer_payment_summary" ->
                        legacyRebuildService.rebuildCustomerPaymentSummaryProjection();
                case "ledger_balance" ->
                        legacyRebuildService.rebuildLedgerBalanceProjection();
                case "merchant_revenue" ->
                        legacyRebuildService.rebuildMerchantRevenueProjection();
                default -> throw new IllegalArgumentException(
                        "No rebuild handler for projection: " + projectionName);
            }

            markDone(executionId, projectionName);
            meterRegistry.counter("projection.rebuild.completed",
                    "projection", projectionName, "outcome", "success").increment();

        } catch (Exception e) {
            log.error("ProjectionRebuildCoordinator: rebuild FAILED executionId={} projection={}",
                    executionId, projectionName, e);
            markFailed(executionId, projectionName, e.getMessage());
            meterRegistry.counter("projection.rebuild.completed",
                    "projection", projectionName, "outcome", "failure").increment();
        } finally {
            activeRebuildMap.remove(projectionName);
        }
    }

    // ── Status update helpers — each runs in its own REQUIRES_NEW transaction ──

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markBuilding(Long executionId, String projectionName) {
        executionRepo.findById(executionId).ifPresent(exec -> {
            exec.setStatus(STATUS_BUILDING);
            executionRepo.save(exec);
        });
        log.info("ProjectionRebuildCoordinator: execution {} BUILDING projection={}",
                executionId, projectionName);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markDone(Long executionId, String projectionName) {
        executionRepo.findById(executionId).ifPresent(exec -> {
            exec.setStatus(STATUS_DONE);
            exec.setCompletedAt(LocalDateTime.now());
            executionRepo.save(exec);
        });
        log.info("ProjectionRebuildCoordinator: execution {} DONE projection={}",
                executionId, projectionName);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(Long executionId, String projectionName, String errorMessage) {
        executionRepo.findById(executionId).ifPresent(exec -> {
            exec.setStatus(STATUS_FAILED);
            exec.setCompletedAt(LocalDateTime.now());
            exec.setErrorMessage(errorMessage != null
                    ? errorMessage.substring(0, Math.min(errorMessage.length(), 2000))
                    : "Unknown error");
            executionRepo.save(exec);
        });
        log.warn("ProjectionRebuildCoordinator: execution {} FAILED projection={} error={}",
                executionId, projectionName, errorMessage);
    }
}
