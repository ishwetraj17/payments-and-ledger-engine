package com.firstclub.payments.repository;

import com.firstclub.payments.entity.DeadLetterMessage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface DeadLetterMessageRepository extends JpaRepository<DeadLetterMessage, Long> {

    List<DeadLetterMessage> findBySource(String source);

    List<DeadLetterMessage> findByFailureCategory(String failureCategory);

    List<DeadLetterMessage> findBySourceAndFailureCategory(String source, String failureCategory);

    /** Groups DLQ entries by failure category for the ops summary dashboard. */
    @Query("SELECT d.failureCategory, COUNT(d) FROM DeadLetterMessage d GROUP BY d.failureCategory ORDER BY COUNT(d) DESC")
    List<Object[]> countGroupedByFailureCategory();

    /** Groups DLQ entries by source (OUTBOX / WEBHOOK) for the ops summary dashboard. */
    @Query("SELECT d.source, COUNT(d) FROM DeadLetterMessage d GROUP BY d.source ORDER BY COUNT(d) DESC")
    List<Object[]> countGroupedBySource();

    /**
     * Returns the oldest {@code created_at} timestamp across all DLQ entries.
     * Returns an empty list when the table is empty.
     */
    @Query("SELECT d.createdAt FROM DeadLetterMessage d ORDER BY d.createdAt ASC")
    List<java.time.LocalDateTime> findOldestCreatedAt(org.springframework.data.domain.Pageable pageable);

    /** Convenience override for {@link #findOldestCreatedAt} — returns at most 1 row. */
    default List<java.time.LocalDateTime> findOldestCreatedAt() {
        return findOldestCreatedAt(org.springframework.data.domain.PageRequest.of(0, 1));
    }

    /** Returns entries older than {@code threshold}, sorted by createdAt ASC. */
    @Query("SELECT d FROM DeadLetterMessage d WHERE d.createdAt < :threshold ORDER BY d.createdAt ASC")
    List<com.firstclub.payments.entity.DeadLetterMessage> findOlderThan(
            @org.springframework.data.repository.query.Param("threshold") java.time.LocalDateTime threshold);

    /** Groups DLQ entries by failure_class for the unified DLQ summary. */
    @Query("SELECT d.failureClass, COUNT(d) FROM DeadLetterMessage d GROUP BY d.failureClass ORDER BY COUNT(d) DESC")
    List<Object[]> countGroupedByFailureClass();
}
