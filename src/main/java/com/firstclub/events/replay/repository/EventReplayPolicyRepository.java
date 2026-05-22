package com.firstclub.events.replay.repository;

import com.firstclub.events.replay.entity.EventReplayPolicy;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * Repository for {@link EventReplayPolicy} — the DB-backed overlay for per-event-type replay policies.
 */
public interface EventReplayPolicyRepository extends JpaRepository<EventReplayPolicy, Long> {

    /** Returns the DB-backed policy override for the given event type, if one exists. */
    Optional<EventReplayPolicy> findByEventType(String eventType);

    /** Removes the DB-backed policy override for the given event type. */
    void deleteByEventType(String eventType);
}
