package com.firstclub.events.replay;

import com.firstclub.events.entity.DomainEvent;
import com.firstclub.events.replay.entity.EventReplayPolicy;
import com.firstclub.events.replay.repository.EventReplayPolicyRepository;
import com.firstclub.events.repository.DomainEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ReplaySafetyServiceTest {

    @Mock DomainEventRepository    domainEventRepository;
    @Mock EventReplayPolicyRepository policyRepository;

    SimpleMeterRegistry registry;
    ReplaySafetyService service;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        when(policyRepository.findAll()).thenReturn(List.of());
        service  = new ReplaySafetyService(domainEventRepository, policyRepository, registry);
        service.init();
        when(domainEventRepository.existsByOriginalEventId(any())).thenReturn(false);
    }

    private static Long any() { return org.mockito.ArgumentMatchers.anyLong(); }

    private DomainEvent event(Long id, String eventType, boolean replayed) {
        return DomainEvent.builder()
                .id(id)
                .eventType(eventType)
                .replayed(replayed)
                .payload("{}")
                .build();
    }

    // ── Rule 1: no replay of replays ─────────────────────────────────────────

    @Test
    void checkCanReplay_sourceIsReplay_blocked() {
        DomainEvent replayEvent = event(1L, "PAYMENT_SUCCEEDED", true);

        ReplaySafetyService.ReplaySafetyCheckResult result = service.checkCanReplay(replayEvent);

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("replay chains are not allowed");
    }

    @Test
    void checkCanReplay_sourceIsReplay_incrementsBlockedCounter() {
        DomainEvent replayEvent = event(1L, "PAYMENT_SUCCEEDED", true);
        service.checkCanReplay(replayEvent);

        assertThat(registry.find("replay.check.blocked").tag("reason", "replay_chain")
                .counter().count()).isEqualTo(1.0);
        assertThat(registry.find("replay.check.total").tag("result", "blocked")
                .counter().count()).isEqualTo(1.0);
    }

    // ── Rule 2: BLOCKED policy ────────────────────────────────────────────────

    @Test
    void checkCanReplay_blockedEventType_blocked() {
        DomainEvent event = event(2L, "REFUND_ISSUED", false);

        ReplaySafetyService.ReplaySafetyCheckResult result = service.checkCanReplay(event);

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("BLOCKED replay policy");
    }

    @Test
    void checkCanReplay_blockedEventType_incrementsPolicyBlockedCounter() {
        service.checkCanReplay(event(2L, "REFUND_ISSUED", false));

        assertThat(registry.find("replay.check.blocked").tag("reason", "policy_blocked")
                .counter().count()).isEqualTo(1.0);
    }

    // ── Rule 3: IDEMPOTENT_ONLY — already replayed ────────────────────────────

    @Test
    void checkCanReplay_idempotentOnlyAlreadyReplayed_blocked() {
        when(domainEventRepository.existsByOriginalEventId(3L)).thenReturn(true);
        DomainEvent event = event(3L, "PAYMENT_SUCCEEDED", false);

        ReplaySafetyService.ReplaySafetyCheckResult result = service.checkCanReplay(event);

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("already been replayed");
    }

    @Test
    void checkCanReplay_idempotentOnlyAlreadyReplayed_incrementsAlreadyReplayedCounter() {
        when(domainEventRepository.existsByOriginalEventId(3L)).thenReturn(true);
        service.checkCanReplay(event(3L, "PAYMENT_SUCCEEDED", false));

        assertThat(registry.find("replay.check.blocked").tag("reason", "already_replayed")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void checkCanReplay_idempotentOnlyFirstReplay_allowed() {
        when(domainEventRepository.existsByOriginalEventId(4L)).thenReturn(false);
        DomainEvent event = event(4L, "PAYMENT_SUCCEEDED", false);

        ReplaySafetyService.ReplaySafetyCheckResult result = service.checkCanReplay(event);

        assertThat(result.allowed()).isTrue();
        assertThat(result.reason()).isNull();
    }

    // ── Rule 4: ALLOW policy ──────────────────────────────────────────────────

    @Test
    void checkCanReplay_allowPolicy_alwaysAllowed() {
        DomainEvent event = event(5L, "SUBSCRIPTION_ACTIVATED", false);

        ReplaySafetyService.ReplaySafetyCheckResult result = service.checkCanReplay(event);

        assertThat(result.allowed()).isTrue();
    }

    @Test
    void checkCanReplay_allowed_incrementsAllowedCounter() {
        service.checkCanReplay(event(7L, "SUBSCRIPTION_ACTIVATED", false));

        assertThat(registry.find("replay.check.total").tag("result", "allowed")
                .counter().count()).isEqualTo(1.0);
    }

    // ── policyFor — static map fallback ──────────────────────────────────────

    @Test
    void policyFor_blockedType_returnsBlocked() {
        assertThat(service.policyFor("REFUND_ISSUED")).isEqualTo(ReplayPolicy.BLOCKED);
    }

    @Test
    void policyFor_idempotentType_returnsIdempotentOnly() {
        assertThat(service.policyFor("PAYMENT_SUCCEEDED")).isEqualTo(ReplayPolicy.IDEMPOTENT_ONLY);
        assertThat(service.policyFor("INVOICE_CREATED")).isEqualTo(ReplayPolicy.IDEMPOTENT_ONLY);
    }

    @Test
    void policyFor_unknownType_returnsAllow() {
        assertThat(service.policyFor("COMPLETELY_NEW_EVENT")).isEqualTo(ReplayPolicy.ALLOW);
    }

    // ── testUnknownEventType_defaultsToAllow ─────────────────────────────────

    @Test
    void testUnknownEventType_defaultsToAllow() {
        DomainEvent event = event(6L, "UNKNOWN_EVENT_TYPE", false);

        ReplaySafetyService.ReplaySafetyCheckResult result = service.checkCanReplay(event);

        assertThat(result.allowed()).isTrue();
    }

    // ── testDbPolicy_overridesStaticMap ───────────────────────────────────────

    @Test
    void testDbPolicy_overridesStaticMap() {
        EventReplayPolicy dbOverride = EventReplayPolicy.builder()
                .id(1L)
                .eventType("SUBSCRIPTION_ACTIVATED")
                .policy("BLOCKED")
                .reason("Test override")
                .build();
        when(policyRepository.findAll()).thenReturn(List.of(dbOverride));

        service.refreshPolicyCache();

        assertThat(service.policyFor("SUBSCRIPTION_ACTIVATED"))
                .as("DB BLOCKED override must take precedence over static ALLOW")
                .isEqualTo(ReplayPolicy.BLOCKED);
    }

    @Test
    void testDbPolicy_blocksEventTypeThatWasAllowed() {
        EventReplayPolicy dbOverride = EventReplayPolicy.builder()
                .id(2L)
                .eventType("SUBSCRIPTION_CANCELLED")
                .policy("IDEMPOTENT_ONLY")
                .reason("Tighten policy in prod")
                .build();
        when(policyRepository.findAll()).thenReturn(List.of(dbOverride));

        service.refreshPolicyCache();

        assertThat(service.policyFor("SUBSCRIPTION_CANCELLED"))
                .isEqualTo(ReplayPolicy.IDEMPOTENT_ONLY);

        DomainEvent event = event(10L, "SUBSCRIPTION_CANCELLED", false);
        when(domainEventRepository.existsByOriginalEventId(10L)).thenReturn(true);
        ReplaySafetyService.ReplaySafetyCheckResult result = service.checkCanReplay(event);
        assertThat(result.allowed()).isFalse();
    }

    // ── testCacheRefresh_picksUpNewPolicy ─────────────────────────────────────

    @Test
    void testCacheRefresh_picksUpNewPolicy() {
        assertThat(service.policyFor("PAYMENT_ATTEMPT_FAILED")).isEqualTo(ReplayPolicy.ALLOW);

        EventReplayPolicy newOverride = EventReplayPolicy.builder()
                .id(3L)
                .eventType("PAYMENT_ATTEMPT_FAILED")
                .policy("BLOCKED")
                .reason("Temporarily blocked for investigation")
                .build();
        when(policyRepository.findAll()).thenReturn(List.of(newOverride));

        service.refreshPolicyCache();

        assertThat(service.policyFor("PAYMENT_ATTEMPT_FAILED"))
                .as("After cache refresh, new DB policy must be visible")
                .isEqualTo(ReplayPolicy.BLOCKED);
    }

    @Test
    void testCacheRefresh_removedOverride_fallsBackToStaticMap() {
        EventReplayPolicy override = EventReplayPolicy.builder()
                .id(4L).eventType("REFUND_ISSUED").policy("ALLOW").reason("temp").build();
        when(policyRepository.findAll()).thenReturn(List.of(override));
        service.refreshPolicyCache();
        assertThat(service.policyFor("REFUND_ISSUED")).isEqualTo(ReplayPolicy.ALLOW);

        when(policyRepository.findAll()).thenReturn(List.of());
        service.refreshPolicyCache();

        assertThat(service.policyFor("REFUND_ISSUED"))
                .as("After removing DB override, static BLOCKED policy must be restored")
                .isEqualTo(ReplayPolicy.BLOCKED);
    }

    @Test
    void testCacheRefresh_ignoresUnknownPolicyValues() {
        EventReplayPolicy badRow = EventReplayPolicy.builder()
                .id(5L).eventType("SOME_EVENT").policy("INVALID_VALUE").build();
        when(policyRepository.findAll()).thenReturn(List.of(badRow));

        service.refreshPolicyCache();

        assertThat(service.policyFor("SOME_EVENT"))
                .as("Unknown policy value must be ignored — fallback to ALLOW")
                .isEqualTo(ReplayPolicy.ALLOW);
    }

    // ── ReplaySafetyCheckResult helpers ───────────────────────────────────────

    @Test
    void checkResult_ok_allowedTrueReasonNull() {
        var ok = ReplaySafetyService.ReplaySafetyCheckResult.ok();
        assertThat(ok.allowed()).isTrue();
        assertThat(ok.reason()).isNull();
    }

    @Test
    void checkResult_blocked_allowedFalseReasonSet() {
        var blocked = ReplaySafetyService.ReplaySafetyCheckResult.blocked("test reason");
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.reason()).isEqualTo("test reason");
    }
}
