package com.firstclub.outbox.throughput;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.firstclub.outbox.entity.OutboxEvent;
import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Batches multiple domain events into a single {@code saveAll} call, reducing
 * per-event DB round trips from N inserts to one multi-row INSERT.
 *
 * <h3>When to use</h3>
 * Use from services that publish many events in a tight loop within the same
 * transaction (e.g. a batch import that fires {@code PAYMENT_CREATED} for each
 * payment).  A single batch of 100 events reduces write amplification 100×.
 *
 * <h3>Thread-safety</h3>
 * This component is stateless.  The caller builds the event list and passes it
 * to {@link #publishAll} — no shared mutable state.
 *
 * <h3>Exactly-once guarantee</h3>
 * The batch insert joins the caller's transaction via {@code REQUIRED} propagation,
 * so all events and the business change commit atomically or not at all.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxFlushCoalescer {

    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper          objectMapper;

    /**
     * Serializes and persists all {@code (eventType, payload)} pairs in a
     * single {@code saveAll} call.
     *
     * <p>Must be called inside an active transaction (propagation = REQUIRED).
     *
     * @param events list of event type + payload tuples
     * @return number of events persisted
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public int publishAll(List<EventTuple> events) {
        if (events == null || events.isEmpty()) return 0;

        List<OutboxEvent> entities = new ArrayList<>(events.size());
        LocalDateTime now = LocalDateTime.now();

        for (EventTuple tuple : events) {
            String json;
            try {
                json = objectMapper.writeValueAsString(tuple.payload());
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException(
                        "Cannot serialize payload for event " + tuple.eventType(), e);
            }
            entities.add(OutboxEvent.builder()
                    .eventType(tuple.eventType())
                    .payload(json)
                    .status(OutboxEventStatus.NEW)
                    .attempts(0)
                    .nextAttemptAt(now)
                    .build());
        }

        outboxEventRepository.saveAll(entities);
        log.debug("[OUTBOX-COALESCER] Batch-inserted {} events", entities.size());
        return entities.size();
    }

    /** Immutable tuple pairing an event type with its unserialized payload. */
    public record EventTuple(String eventType, Object payload) {}
}
