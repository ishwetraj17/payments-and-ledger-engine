package com.firstclub.events.replay.controller;

import com.firstclub.events.replay.ReplayPolicy;
import com.firstclub.events.replay.ReplaySafetyService;
import com.firstclub.events.replay.entity.EventReplayPolicy;
import com.firstclub.events.replay.repository.EventReplayPolicyRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Admin REST API for managing per-event-type replay policies stored in the database.
 * DB overrides take precedence over the static policy map in {@link ReplaySafetyService}.
 */
@RestController
@RequestMapping("/api/v2/admin/replay-policies")
@RequiredArgsConstructor
@Validated
@Slf4j
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Replay Policy Admin", description = "Admin APIs for managing DB-backed replay policies")
public class ReplayPolicyAdminController {

    private final EventReplayPolicyRepository policyRepository;
    private final ReplaySafetyService         replaySafetyService;

    @GetMapping
    @Operation(summary = "List all policies", description = "Returns all DB-backed policy overrides and the effective policy for each registered event type")
    public ResponseEntity<List<PolicyResponse>> listPolicies() {
        List<PolicyResponse> rows = policyRepository.findAll().stream()
                .map(row -> new PolicyResponse(
                        row.getEventType(),
                        row.getPolicy(),
                        row.getReason(),
                        row.getCreatedBy(),
                        true))
                .collect(Collectors.toList());

        replaySafetyService.staticPolicies().forEach((eventType, policy) -> {
            boolean alreadyInDb = rows.stream()
                    .anyMatch(r -> r.getEventType().equals(eventType));
            if (!alreadyInDb) {
                rows.add(new PolicyResponse(eventType, policy.name(), null, "static", false));
            }
        });

        return ResponseEntity.ok(rows);
    }

    @PutMapping("/{eventType}")
    @Transactional
    @Operation(summary = "Upsert a policy override", description = "Creates or updates a DB-backed replay policy for the given event type")
    public ResponseEntity<PolicyResponse> upsertPolicy(
            @PathVariable String eventType,
            @Valid @RequestBody UpsertPolicyRequest request) {

        ReplayPolicy.valueOf(request.getPolicy());

        EventReplayPolicy existing = policyRepository.findByEventType(eventType).orElse(null);
        EventReplayPolicy entity;
        if (existing != null) {
            existing.setPolicy(request.getPolicy());
            existing.setReason(request.getReason());
            entity = policyRepository.save(existing);
        } else {
            entity = policyRepository.save(EventReplayPolicy.builder()
                    .eventType(eventType)
                    .policy(request.getPolicy())
                    .reason(request.getReason())
                    .createdBy("admin")
                    .build());
        }

        replaySafetyService.refreshPolicyCache();
        log.info("[REPLAY-POLICY] Upserted policy for event type '{}' → {}", eventType, request.getPolicy());
        return ResponseEntity.ok(new PolicyResponse(
                entity.getEventType(), entity.getPolicy(), entity.getReason(), entity.getCreatedBy(), true));
    }

    @DeleteMapping("/{eventType}")
    @Transactional
    @Operation(summary = "Remove a policy override", description = "Deletes the DB override; effective policy reverts to the static map or ALLOW")
    public ResponseEntity<Map<String, String>> removePolicy(@PathVariable String eventType) {
        policyRepository.deleteByEventType(eventType);
        replaySafetyService.refreshPolicyCache();
        log.info("[REPLAY-POLICY] Removed DB override for event type '{}'", eventType);
        ReplayPolicy fallback = replaySafetyService.staticPolicies().getOrDefault(eventType, ReplayPolicy.ALLOW);
        return ResponseEntity.ok(Map.of(
                "eventType", eventType,
                "effectivePolicy", fallback.name(),
                "source", replaySafetyService.staticPolicies().containsKey(eventType) ? "static" : "default"));
    }

    // ── DTOs ────────────────────────────────────────────────────────────────

    @Data
    public static class UpsertPolicyRequest {
        @NotBlank
        private String policy;
        private String reason;
    }

    @Data
    public static class PolicyResponse {
        private final String  eventType;
        private final String  policy;
        private final String  reason;
        private final String  createdBy;
        private final boolean dbOverride;
    }
}
