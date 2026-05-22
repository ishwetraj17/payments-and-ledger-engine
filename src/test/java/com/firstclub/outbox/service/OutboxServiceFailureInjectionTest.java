package com.firstclub.outbox.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.firstclub.outbox.entity.OutboxEvent;
import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.handler.OutboxEventHandler;
import com.firstclub.outbox.handler.OutboxEventHandlerRegistry;
import com.firstclub.outbox.lease.OutboxLeaseRecoveryService;
import com.firstclub.outbox.ordering.OutboxPrioritySelector;
import com.firstclub.outbox.repository.OutboxEventRepository;
import com.firstclub.payments.repository.DeadLetterMessageRepository;
import com.firstclub.platform.chaos.FailureInjectionService;
import com.firstclub.platform.chaos.FailureScenario;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Tests that FailureInjectionService is correctly wired into OutboxService.processSingleEvent().
 *
 * The FailureInjectionService is an optional dependency (injected via @Autowired(required=false)),
 * so it must be set via ReflectionTestUtils after @InjectMocks construction.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OutboxService — Failure Injection Tests")
class OutboxServiceFailureInjectionTest {

    @Mock private OutboxEventRepository       outboxEventRepository;
    @Mock private DeadLetterMessageRepository  deadLetterRepository;
    @Mock private OutboxEventHandlerRegistry   handlerRegistry;
    @Mock private MeterRegistry               meterRegistry;
    @Mock private Counter                     outboxFailedCounterMock;
    @Spy  private ObjectMapper                objectMapper = new ObjectMapper();
    @Mock private OutboxPrioritySelector      prioritySelector;
    @Mock private OutboxLeaseRecoveryService  leaseRecoveryService;
    @Spy  private OutboxIntegrityService      integrityService = new OutboxIntegrityService();
    @Mock private FailureInjectionService     failureInjectionService;
    @Mock private OutboxEventHandler          handler;

    @InjectMocks
    private OutboxService outboxService;

    private OutboxEvent event;

    @BeforeEach
    void setUp() {
        when(meterRegistry.counter("outbox_failed_total")).thenReturn(outboxFailedCounterMock);
        outboxService.init();

        // Wire the optional dependency manually
        ReflectionTestUtils.setField(outboxService, "failureInjectionService", failureInjectionService);

        event = OutboxEvent.builder()
                .id(42L)
                .eventType("PAYMENT_CONFIRMED")
                .payload("{\"intentId\":1}")
                .status(OutboxEventStatus.PROCESSING)
                .attempts(0)
                .nextAttemptAt(LocalDateTime.now())
                .build();

        when(outboxEventRepository.findById(42L)).thenReturn(Optional.of(event));
        when(handlerRegistry.resolve("PAYMENT_CONFIRMED")).thenReturn(Optional.of(handler));
    }

    @Nested
    @DisplayName("shouldInject returns true")
    class InjectionActive {

        @BeforeEach
        void enableInjection() {
            when(failureInjectionService.shouldInject(FailureScenario.OUTBOX_HANDLER_FAILURE))
                    .thenReturn(true);
        }

        @Test
        @DisplayName("throws RuntimeException before handler is invoked")
        void handlerIsNeverCalled() throws Exception {
            outboxService.processSingleEvent(42L);

            verify(handler, never()).handle(any());
        }

        @Test
        @DisplayName("event attempts are incremented")
        void attemptsIncremented() {
            outboxService.processSingleEvent(42L);

            assertThat(event.getAttempts()).isEqualTo(1);
        }

        @Test
        @DisplayName("event status is set to NEW for retry (attempt < MAX_ATTEMPTS)")
        void eventResetToNewForRetry() {
            outboxService.processSingleEvent(42L);

            assertThat(event.getStatus()).isEqualTo(OutboxEventStatus.NEW);
        }

        @Test
        @DisplayName("event is saved after injection failure")
        void eventIsSaved() {
            outboxService.processSingleEvent(42L);

            verify(outboxEventRepository).save(event);
        }

        @Test
        @DisplayName("last error message contains CHAOS marker")
        void lastErrorContainsChaosMarker() {
            outboxService.processSingleEvent(42L);

            assertThat(event.getLastError()).contains("CHAOS");
        }
    }

    @Nested
    @DisplayName("shouldInject returns false")
    class InjectionInactive {

        @BeforeEach
        void disableInjection() {
            when(failureInjectionService.shouldInject(FailureScenario.OUTBOX_HANDLER_FAILURE))
                    .thenReturn(false);
        }

        @Test
        @DisplayName("handler is invoked normally when injection is inactive")
        void handlerIsInvoked() throws Exception {
            outboxService.processSingleEvent(42L);

            verify(handler).handle(event);
        }

        @Test
        @DisplayName("event status is set to DONE on successful handler execution")
        void eventMarkedDone() {
            outboxService.processSingleEvent(42L);

            assertThat(event.getStatus()).isEqualTo(OutboxEventStatus.DONE);
        }
    }

    @Nested
    @DisplayName("failureInjectionService is null (production path)")
    class NullInjectionService {

        @BeforeEach
        void clearInjectionService() {
            ReflectionTestUtils.setField(outboxService, "failureInjectionService", null);
        }

        @Test
        @DisplayName("handler is invoked when injection service is absent")
        void handlerInvokedWithNullInjector() throws Exception {
            outboxService.processSingleEvent(42L);

            verify(handler).handle(event);
        }

        @Test
        @DisplayName("event is marked DONE when injection service is absent")
        void eventMarkedDoneWithNullInjector() {
            outboxService.processSingleEvent(42L);

            assertThat(event.getStatus()).isEqualTo(OutboxEventStatus.DONE);
        }
    }
}
