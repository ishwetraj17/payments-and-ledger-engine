package com.firstclub.reporting.projections;

import com.firstclub.reporting.projections.entity.ProjectionRebuildExecution;
import com.firstclub.reporting.projections.repository.ProjectionRebuildExecutionRepository;
import com.firstclub.reporting.projections.service.ProjectionRebuildCoordinator;
import com.firstclub.reporting.projections.service.ProjectionRebuildService;
import com.firstclub.reporting.projections.service.ShadowTableManager;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link ProjectionRebuildCoordinator}.
 * Pure Mockito — no Spring context.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ProjectionRebuildCoordinator — Unit Tests")
class ProjectionRebuildCoordinatorTest {

    @Mock
    private ProjectionRebuildExecutionRepository executionRepo;

    @Mock
    private ShadowTableManager shadowTableManager;

    @Mock
    private ProjectionRebuildService legacyRebuildService;

    private MeterRegistry meterRegistry;

    @InjectMocks
    private ProjectionRebuildCoordinator coordinator;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        coordinator = new ProjectionRebuildCoordinator(
                executionRepo, shadowTableManager, legacyRebuildService, meterRegistry);
    }

    // ── testStartRebuild_createsExecutionAndDelegates ────────────────────────

    @Test
    @DisplayName("startRebuild — creates execution record and delegates to legacy service")
    void testStartRebuild_createsExecutionAndDelegates() {
        // No active BUILDING execution
        when(executionRepo.findFirstByProjectionNameAndStatusOrderByStartedAtDesc(
                "customer_billing_summary", "BUILDING"))
                .thenReturn(Optional.empty());

        // Stub save to return an entity with ID
        ProjectionRebuildExecution saved = ProjectionRebuildExecution.builder()
                .id(42L)
                .projectionName("customer_billing_summary")
                .status("PENDING")
                .shadowTable("customer_billing_summary_projection_shadow")
                .build();
        when(executionRepo.save(any(ProjectionRebuildExecution.class))).thenReturn(saved);
        when(executionRepo.findById(42L)).thenReturn(Optional.of(saved));
        when(shadowTableManager.shadowTableName("customer_billing_summary"))
                .thenReturn("customer_billing_summary_projection_shadow");

        Long executionId = coordinator.startRebuild("customer_billing_summary");

        assertThat(executionId).isEqualTo(42L);
        verify(executionRepo).save(argThat(exec ->
                "customer_billing_summary".equals(exec.getProjectionName())
                && "PENDING".equals(exec.getStatus())));
    }

    // ── testConcurrentRebuildRejected ────────────────────────────────────────

    @Test
    @DisplayName("startRebuild — rejects second rebuild when first is BUILDING")
    void testConcurrentRebuildRejected() {
        ProjectionRebuildExecution activeExec = ProjectionRebuildExecution.builder()
                .id(10L)
                .projectionName("merchant_revenue")
                .status("BUILDING")
                .build();

        when(executionRepo.findFirstByProjectionNameAndStatusOrderByStartedAtDesc(
                "merchant_revenue", "BUILDING"))
                .thenReturn(Optional.of(activeExec));

        assertThatThrownBy(() -> coordinator.startRebuild("merchant_revenue"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already BUILDING")
                .hasMessageContaining("executionId=10");
    }

    // ── testRebuildFailure_updatesExecutionToFailed ──────────────────────────

    @Test
    @DisplayName("executeBuild — marks execution FAILED when rebuild throws")
    void testRebuildFailure_updatesExecutionToFailed() {
        ProjectionRebuildExecution exec = ProjectionRebuildExecution.builder()
                .id(7L)
                .projectionName("invoice_summary")
                .status("PENDING")
                .build();
        when(executionRepo.findById(7L)).thenReturn(Optional.of(exec));
        when(executionRepo.save(any())).thenReturn(exec);

        doThrow(new RuntimeException("DB connection lost"))
                .when(legacyRebuildService).rebuildInvoiceSummaryProjection();

        coordinator.executeBuild(7L, "invoice_summary");

        // Should have called save with FAILED status
        verify(executionRepo, atLeastOnce()).save(argThat(e ->
                "FAILED".equals(e.getStatus())
                && e.getErrorMessage() != null
                && e.getErrorMessage().contains("DB connection lost")));
    }

    // ── testUnsupportedProjection_throwsIllegalArgument ──────────────────────

    @Test
    @DisplayName("startRebuild — throws IllegalArgumentException for unsupported projection")
    void testUnsupportedProjection_throwsIllegalArgument() {
        assertThatThrownBy(() -> coordinator.startRebuild("nonexistent_projection"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported projection");
    }

    // ── testIsRebuilding ─────────────────────────────────────────────────────

    @Test
    @DisplayName("isRebuilding — returns false before any rebuild starts")
    void testIsRebuilding_falseByDefault() {
        assertThat(coordinator.isRebuilding("ledger_balance")).isFalse();
    }
}
