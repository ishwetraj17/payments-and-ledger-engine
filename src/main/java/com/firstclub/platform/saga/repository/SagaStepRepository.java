package com.firstclub.platform.saga.repository;

import com.firstclub.platform.saga.entity.SagaStep;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Spring Data repository for {@link SagaStep}.
 */
@Repository
public interface SagaStepRepository extends JpaRepository<SagaStep, Long> {

    /**
     * Returns all steps for a given saga execution, ordered by their ID
     * (which reflects insertion order for the append-only step log).
     *
     * @param sagaId the saga execution primary key
     * @return ordered list of steps for the saga
     */
    List<SagaStep> findBySagaId(Long sagaId);

    /**
     * Looks up a specific named step within a saga execution.
     *
     * @param sagaId   the saga execution primary key
     * @param stepName the step name constant
     * @return the matching step, or empty if not yet recorded
     */
    Optional<SagaStep> findBySagaIdAndStepName(Long sagaId, String stepName);
}
