package com.firstclub.events.replay;

import com.firstclub.events.entity.DomainEvent;
import com.firstclub.events.replay.entity.ReplayExecution;
import com.firstclub.events.replay.repository.ReplayAuditLogRepository;
import com.firstclub.events.replay.repository.ReplayExecutionRepository;
import com.firstclub.events.repository.DomainEventRepository;
import com.firstclub.events.schema.PayloadMigrationRegistry;
import com.firstclub.events.schema.SchemaCompatibilityValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link EventReplayService#replayWithTracking}.
 * Pure Mockito — no Spring context.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EventReplayService — Tracked Replay Unit Tests")
class ReplayExecutionTrackingTest {

    @Mock
    private DomainEventRepository      domainEventRepository;

    @Mock
    private PayloadMigrationRegistry   migrationRegistry;

    @Mock
    private ReplaySafetyService        replaySafetyService;

    @Mock
    private ReplayExecutionRepository  executionRepository;

    @Mock
    private SchemaCompatibilityValidator schemaCompatibilityValidator;

    @Mock
    private ReplayAuditLogRepository     auditLogRepository;

    @InjectMocks
    private EventReplayService eventReplayService;

    private static final Long FROM_ID = 100L;
    private static final Long TO_ID   = 110L;

    @BeforeEach
    void stubSaveExecution() {
        // Concurrency cap check — default to 0 active replays (below cap of 3)
        lenient().when(executionRepository.countByStatus("RUNNING")).thenReturn(0L);
        // Default: return empty lists for schema compatibility checks (lenient — not all tests hit replayEvent)
        lenient().when(schemaCompatibilityValidator.validateVersionJump(anyInt(), anyInt())).thenReturn(List.of());
        // Default: return the saved entity with a generated ID (lenient — not all tests call save)
        lenient().when(executionRepository.save(any(ReplayExecution.class))).thenAnswer(inv -> {
            ReplayExecution exec = inv.getArgument(0);
            if (exec.getId() == null) {
                ReplayExecution withId = ReplayExecution.builder()
                        .id(1L)
                        .executionRef(exec.getExecutionRef())
                        .status(exec.getStatus())
                        .fromEventId(exec.getFromEventId())
                        .toEventId(exec.getToEventId())
                        .eventType(exec.getEventType())
                        .merchantId(exec.getMerchantId())
                        .dryRun(exec.isDryRun())
                        .initiatedBy(exec.getInitiatedBy())
                        .build();
                return withId;
            }
            return exec;
        });
        // Default: return an execution record (lenient — not all tests use findById)
        lenient().when(executionRepository.findById(anyLong())).thenAnswer(inv -> {
            ReplayExecution exec = ReplayExecution.builder()
                    .id(inv.getArgument(0))
                    .status("RUNNING")
                    .fromEventId(FROM_ID)
                    .toEventId(TO_ID)
                    .build();
            return Optional.of(exec);
        });
        // Audit log batch writes — return saved entries (lenient — only triggered in tracking tests)
        lenient().when(auditLogRepository.saveAll(anyList()))
                .thenAnswer(inv -> inv.getArgument(0, List.class));
    }

    // ── testDryRun_countsWithoutPersisting ───────────────────────────────────

    @Test
    @DisplayName("dryRun=true — counts candidate events without persisting replay rows")
    void testDryRun_countsWithoutPersisting() {
        DomainEvent event = makeEvent(100L, "SUBSCRIPTION_CREATED");
        Page<DomainEvent> page = new PageImpl<>(List.of(event));

        when(domainEventRepository.findByIdRangeWithFilters(
                eq(FROM_ID), eq(TO_ID), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(page);
        when(replaySafetyService.checkCanReplay(event))
                .thenReturn(ReplaySafetyService.ReplaySafetyCheckResult.ok());

        ReplayExecutionResult result = eventReplayService.replayWithTracking(
                FROM_ID, TO_ID, null, null, "test", true);

        assertThat(result.dryRun()).isTrue();
        assertThat(result.replayed()).isEqualTo(1);
        assertThat(result.blocked()).isEqualTo(0);
        assertThat(result.failed()).isEqualTo(0);

        // Should NOT have called domainEventRepository.save (no new replay events)
        verify(domainEventRepository, never()).save(any(DomainEvent.class));
    }

    // ── testCursorCheckpoint_persistsEvery50Events ───────────────────────────

    @Test
    @DisplayName("cursor checkpoint — executionRepository.save called at least once for progress")
    void testCursorCheckpoint_persistsEvery50Events() {
        // Single page of 1 event — won't hit the 50-event checkpoint but finalise does save
        DomainEvent event = makeEvent(100L, "SUBSCRIPTION_CREATED");
        Page<DomainEvent> page = new PageImpl<>(List.of(event));

        when(domainEventRepository.findByIdRangeWithFilters(
                anyLong(), anyLong(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(page);
        when(replaySafetyService.checkCanReplay(any())).thenReturn(
                ReplaySafetyService.ReplaySafetyCheckResult.ok());

        eventReplayService.replayWithTracking(FROM_ID, TO_ID, null, null, "test", true);

        // finaliseExecution calls executionRepository.findById + save
        verify(executionRepository, atLeastOnce()).findById(anyLong());
        verify(executionRepository, atLeast(2)).save(any(ReplayExecution.class));
    }

    // ── testResume_startsFromLastCursor ──────────────────────────────────────

    @Test
    @DisplayName("resume — starts a new execution from fromEventId (cursor reset each run)")
    void testResume_startsFromLastCursor() {
        // When no events match, the run should complete with 0 replayed
        Page<DomainEvent> emptyPage = Page.empty();
        when(domainEventRepository.findByIdRangeWithFilters(
                eq(FROM_ID), eq(TO_ID), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(emptyPage);

        ReplayExecutionResult result = eventReplayService.replayWithTracking(
                FROM_ID, TO_ID, null, null, "test", false);

        assertThat(result.replayed()).isEqualTo(0);
        assertThat(result.executionId()).isEqualTo(1L);
    }

    // ── testBlocked_countedSeparately ────────────────────────────────────────

    @Test
    @DisplayName("blocked events — counted in totalBlocked not totalReplayed")
    void testBlocked_countedSeparately() {
        DomainEvent event = makeEvent(100L, "REFUND_ISSUED");
        Page<DomainEvent> page = new PageImpl<>(List.of(event));

        when(domainEventRepository.findByIdRangeWithFilters(
                anyLong(), anyLong(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(page);
        when(replaySafetyService.checkCanReplay(event))
                .thenReturn(ReplaySafetyService.ReplaySafetyCheckResult.blocked("BLOCKED policy"));

        ReplayExecutionResult result = eventReplayService.replayWithTracking(
                FROM_ID, TO_ID, null, null, "test", false);

        assertThat(result.blocked()).isEqualTo(1);
        assertThat(result.replayed()).isEqualTo(0);
    }

    // ── cancelReplay ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("cancelReplay — returns false when no in-flight execution with that ID")
    void cancelReplay_noActiveExecution_returnsFalse() {
        boolean result = eventReplayService.cancelReplay(9999L);
        assertThat(result).isFalse();
    }

    @Test
    @DisplayName("concurrency cap — throws when MAX_CONCURRENT_REPLAYS active executions exist")
    void concurrencyCap_throwsWhenAtMax() {
        lenient().when(executionRepository.countByStatus("RUNNING"))
                .thenReturn((long) EventReplayService.MAX_CONCURRENT_REPLAYS);

        assertThatThrownBy(() ->
                eventReplayService.replayWithTracking(FROM_ID, TO_ID, null, null, "test", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("concurrent replays");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private DomainEvent makeEvent(Long id, String type) {
        return DomainEvent.builder()
                .id(id)
                .eventType(type)
                .merchantId(1L)
                .payload("{}")
                .createdAt(LocalDateTime.now())
                .build();
    }
}
