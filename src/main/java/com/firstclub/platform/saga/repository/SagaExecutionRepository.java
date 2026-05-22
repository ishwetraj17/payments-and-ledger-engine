package com.firstclub.platform.saga.repository;

import com.firstclub.platform.saga.entity.SagaExecution;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Spring Data repository for {@link SagaExecution}.
 */
@Repository
public interface SagaExecutionRepository extends JpaRepository<SagaExecution, Long> {

    /**
     * Looks up the execution record for a specific saga type and business reference.
     * Used by {@link com.firstclub.platform.saga.SagaExecutionLogger} to implement
     * upsert semantics (restart an existing saga vs. create a new one).
     *
     * @param sagaType the saga type constant (e.g. "PAYMENT_INTENT_CREATION")
     * @param sagaRef  the business-entity reference key
     * @return the matching execution, or empty if not found
     */
    Optional<SagaExecution> findBySagaTypeAndSagaRef(String sagaType, String sagaRef);

    /**
     * Returns saga executions in a given status, ordered by start time descending.
     * Useful for the ops dashboard to surface stuck or failed sagas.
     *
     * @param status the saga status string (e.g. "FAILED", "COMPENSATING")
     * @return list of executions in that status, newest first
     */
    List<SagaExecution> findByStatusOrderByStartedAtDesc(String status);
}
