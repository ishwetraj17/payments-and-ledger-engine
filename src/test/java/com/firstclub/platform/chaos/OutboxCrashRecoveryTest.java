package com.firstclub.platform.chaos;

import com.firstclub.outbox.entity.OutboxEvent;
import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.lease.OutboxLeaseRecoveryService;
import com.firstclub.outbox.repository.OutboxEventRepository;
import com.firstclub.outbox.scheduler.OutboxStuckEventDetector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit-level chaos tests for outbox crash-recovery semantics.
 *
 * <p>Simulates node crash / lease expiry scenarios using mocks and verifies
 * that the recovery service correctly resets expired leases and that the
 * stuck event detector identifies events beyond the threshold.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("OutboxCrashRecoveryTest — lease expiry and stuck event detection")
class OutboxCrashRecoveryTest {

    @Mock private OutboxEventRepository outboxEventRepository;

    private OutboxLeaseRecoveryService recoveryService;
    private OutboxStuckEventDetector   stuckEventDetector;
    private SimpleMeterRegistry        registry;

    @BeforeEach
    void setUp() {
        recoveryService = new OutboxLeaseRecoveryService(outboxEventRepository);
        registry = new SimpleMeterRegistry();
        stuckEventDetector = new OutboxStuckEventDetector(outboxEventRepository, registry);
        // Invoke registerGauges via reflection (package-private from different package)
        try {
            var m = OutboxStuckEventDetector.class.getDeclaredMethod("registerGauges");
            m.setAccessible(true);
            m.invoke(stuckEventDetector);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ── Lease recovery tests ──────────────────────────────────────────────────

    @Test
    @DisplayName("recoverExpiredLeases_resetsProcessingEventsToNew")
    void recoverExpiredLeases_resetsProcessingEventsToNew() {
        OutboxEvent stuck1 = buildProcessingEvent(1L, "worker-1:100", LocalDateTime.now().minusMinutes(5));
        OutboxEvent stuck2 = buildProcessingEvent(2L, "worker-2:200", LocalDateTime.now().minusMinutes(10));

        when(outboxEventRepository.findByLeaseExpiredBefore(eq(OutboxEventStatus.PROCESSING), any()))
                .thenReturn(List.of(stuck1, stuck2));

        int recovered = recoveryService.recoverExpiredLeases();

        assertThat(recovered).isEqualTo(2);
        // Both events must have their lease and processing fields cleared
        assertThat(stuck1.getStatus()).isEqualTo(OutboxEventStatus.NEW);
        assertThat(stuck1.getProcessingOwner()).isNull();
        assertThat(stuck1.getProcessingStartedAt()).isNull();
        assertThat(stuck1.getLeaseExpiresAt()).isNull();

        assertThat(stuck2.getStatus()).isEqualTo(OutboxEventStatus.NEW);
        assertThat(stuck2.getProcessingOwner()).isNull();
        assertThat(stuck2.getLeaseExpiresAt()).isNull();

        verify(outboxEventRepository).saveAll(List.of(stuck1, stuck2));
    }

    @Test
    @DisplayName("recoverExpiredLeases_whenNoExpiredLeases_returnsZero")
    void recoverExpiredLeases_whenNoExpiredLeases_returnsZero() {
        when(outboxEventRepository.findByLeaseExpiredBefore(any(), any()))
                .thenReturn(List.of());

        int recovered = recoveryService.recoverExpiredLeases();

        assertThat(recovered).isZero();
        verify(outboxEventRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("recoverLegacyStaleLeases_resetsOldProcessingEventsWithoutLease")
    void recoverLegacyStaleLeases_resetsOldProcessingEventsWithoutLease() {
        // Event stuck in PROCESSING with no leaseExpiresAt (pre-V58 row)
        OutboxEvent legacyStuck = buildLegacyProcessingEvent(99L, "worker-old:1",
                LocalDateTime.now().minusMinutes(30));

        when(outboxEventRepository.findStaleProcessingWithoutLease(
                eq(OutboxEventStatus.PROCESSING), any()))
                .thenReturn(List.of(legacyStuck));

        int recovered = recoveryService.recoverLegacyStaleLeases(20);

        assertThat(recovered).isEqualTo(1);
        assertThat(legacyStuck.getStatus()).isEqualTo(OutboxEventStatus.NEW);
        assertThat(legacyStuck.getProcessingOwner()).isNull();
        assertThat(legacyStuck.getProcessingStartedAt()).isNull();
    }

    @Test
    @DisplayName("recoverAll_combinesBothStrategies")
    void recoverAll_combinesBothStrategies() {
        OutboxEvent leaseBased  = buildProcessingEvent(1L, "w1:1", LocalDateTime.now().minusMinutes(5));
        OutboxEvent legacyBased = buildLegacyProcessingEvent(2L, "w2:2", LocalDateTime.now().minusMinutes(25));

        when(outboxEventRepository.findByLeaseExpiredBefore(any(), any()))
                .thenReturn(List.of(leaseBased));
        when(outboxEventRepository.findStaleProcessingWithoutLease(any(), any()))
                .thenReturn(List.of(legacyBased));

        int total = recoveryService.recoverAll(20);

        assertThat(total).isEqualTo(2);
    }

    // ── Stuck event detection tests ───────────────────────────────────────────

    @Test
    @DisplayName("detectStuckEvents_identifiesOldNewEvents")
    void detectStuckEvents_identifiesOldNewEvents() {
        LocalDateTime oldEvent = LocalDateTime.now().minusMinutes(20);

        when(outboxEventRepository.findOldestCreatedAtInStatuses(
                List.of(OutboxEventStatus.NEW)))
                .thenReturn(Optional.of(oldEvent));

        when(outboxEventRepository.countStuckEvents(eq(OutboxEventStatus.NEW), any()))
                .thenReturn(3L);

        stuckEventDetector.detectStuckEvents();

        // Stuck count gauge must reflect 3 stuck events
        double stuckCount = registry.find("outbox.stuck.count").gauge().value();
        assertThat(stuckCount).isEqualTo(3.0);
    }

    @Test
    @DisplayName("detectStuckEvents_emptyQueue_setsZeroAge")
    void detectStuckEvents_emptyQueue_setsZeroAge() {
        when(outboxEventRepository.findOldestCreatedAtInStatuses(any()))
                .thenReturn(Optional.empty());
        when(outboxEventRepository.countStuckEvents(any(), any()))
                .thenReturn(0L);

        stuckEventDetector.detectStuckEvents();

        double ageSeconds = registry.find("outbox.stuck.age.seconds").gauge().value();
        assertThat(ageSeconds).isZero();
        double stuckCount = registry.find("outbox.stuck.count").gauge().value();
        assertThat(stuckCount).isZero();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private OutboxEvent buildProcessingEvent(Long id, String owner, LocalDateTime leaseExpiry) {
        OutboxEvent e = new OutboxEvent();
        e.setId(id);
        e.setStatus(OutboxEventStatus.PROCESSING);
        e.setProcessingOwner(owner);
        e.setProcessingStartedAt(LocalDateTime.now().minusMinutes(10));
        e.setLeaseExpiresAt(leaseExpiry);
        e.setEventType("test.event");
        e.setPayload("{}");
        e.setNextAttemptAt(LocalDateTime.now());
        return e;
    }

    private OutboxEvent buildLegacyProcessingEvent(Long id, String owner, LocalDateTime startedAt) {
        OutboxEvent e = new OutboxEvent();
        e.setId(id);
        e.setStatus(OutboxEventStatus.PROCESSING);
        e.setProcessingOwner(owner);
        e.setProcessingStartedAt(startedAt);
        e.setLeaseExpiresAt(null);  // no lease — pre-V58 row
        e.setEventType("test.event");
        e.setPayload("{}");
        e.setNextAttemptAt(LocalDateTime.now());
        return e;
    }
}
