package com.firstclub.dunning.repository;

import com.firstclub.dunning.entity.DunningAttempt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface DunningAttemptRepository extends JpaRepository<DunningAttempt, Long> {

    List<DunningAttempt> findByStatusAndScheduledAtLessThanEqual(
            DunningAttempt.DunningStatus status, LocalDateTime scheduledAt);

    List<DunningAttempt> findBySubscriptionId(Long subscriptionId);

    List<DunningAttempt> findBySubscriptionIdAndStatus(
            Long subscriptionId, DunningAttempt.DunningStatus status);

    long countBySubscriptionIdAndStatus(Long subscriptionId, DunningAttempt.DunningStatus status);

    /**
     * Selects only legacy (V1) attempts — those with no policy — that are due.
     * The {@code dunning_policy_id IS NULL} filter prevents V1 from touching
     * V2 policy-driven attempts that live in the same table.
     */
    List<DunningAttempt> findByDunningPolicyIdIsNullAndStatusAndScheduledAtLessThanEqual(
            DunningAttempt.DunningStatus status, LocalDateTime threshold);

    /**
     * Combined V1 selection covering both normal and crash-recovery paths:
     *
     * <ul>
     *   <li>{@code SCHEDULED} — normal due attempts.</li>
     *   <li>{@code IN_PROGRESS AND pi_id IS NULL} — crash-recovery: Phase A marked
     *       the attempt IN_PROGRESS but was killed before persisting the PI.
     *       Re-selecting these lets Phase A complete the PI creation without creating
     *       a duplicate.</li>
     * </ul>
     *
     * <p>Attempts that are {@code IN_PROGRESS} with a non-null {@code pi_id} are
     * intentionally excluded — Phase A already completed for them and Phase B/C is
     * still running (or their thread crashed between Phase B and Phase C, which requires
     * manual recovery via {@code forceRetry}).
     */
    @Query(value = """
            SELECT * FROM dunning_attempts
            WHERE dunning_policy_id IS NULL
              AND scheduled_at <= :now
              AND (
                status = 'SCHEDULED'
                OR (status = 'IN_PROGRESS' AND pi_id IS NULL)
              )
            ORDER BY scheduled_at
            """, nativeQuery = true)
    List<DunningAttempt> findV1DueForProcessing(@Param("now") LocalDateTime now);

    /**
     * Row-locking variant of {@link #findV1DueForProcessing} used by the main
     * processing loop.
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} adds defense-in-depth at the database row
     * level on top of the PostgreSQL advisory lock held by {@code SchedulerLockService}.
     * In the unlikely event that two scheduler pods acquire the advisory lock concurrently,
     * or that a future multi-threaded scheduler is introduced, this prevents them from
     * selecting the same attempt row at the same instant.
     *
     * <p>Rows that are already locked by another in-flight transaction are skipped
     * (not blocked), giving each caller a disjoint work set.
     *
     * <p><b>Must be called inside an active transaction</b> so the lock is held until
     * Phase A marks the attempt {@code IN_PROGRESS} and commits.
     */
    @Query(value = """
            SELECT * FROM dunning_attempts
            WHERE dunning_policy_id IS NULL
              AND scheduled_at <= :now
              AND (
                status = 'SCHEDULED'
                OR (status = 'IN_PROGRESS' AND pi_id IS NULL)
              )
            ORDER BY scheduled_at
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<DunningAttempt> findV1DueForProcessingWithLock(@Param("now") LocalDateTime now);

    /**
     * Recovery query: finds V1 attempts stuck in {@code IN_PROGRESS} with no PI
     * (Phase A crashed before persisting the PI) and older than {@code threshold}.
     *
     * <p>The {@code updated_at <= :threshold} filter avoids touching attempts that were
     * claimed recently and are still actively in Phase A on a live node.
     */
    @Query(value = """
            SELECT * FROM dunning_attempts
            WHERE dunning_policy_id IS NULL
              AND status = 'IN_PROGRESS'
              AND pi_id IS NULL
              AND updated_at <= :threshold
            ORDER BY updated_at
            """, nativeQuery = true)
    List<DunningAttempt> findStaleInProgressV1Attempts(@Param("threshold") LocalDateTime threshold);

    /** Used by DunningServiceV2 to find only policy-driven v2 attempts. */
    List<DunningAttempt> findByDunningPolicyIdIsNotNullAndStatusAndScheduledAtLessThanEqual(
            DunningAttempt.DunningStatus status, LocalDateTime threshold);

    /**
     * Find attempts for a subscription whose status is in the given set.
     * Used by {@code cancelRemainingV2Attempts} to cancel both SCHEDULED and IN_PROGRESS
     * siblings when an earlier attempt succeeds.
     */
    List<DunningAttempt> findBySubscriptionIdAndStatusIn(
            Long subscriptionId, Collection<DunningAttempt.DunningStatus> statuses);

    /** Count remaining v2 policy attempts for a subscription. */
    long countBySubscriptionIdAndDunningPolicyIdIsNotNullAndStatus(
            Long subscriptionId, DunningAttempt.DunningStatus status);

    /**
     * Count active (SCHEDULED or IN_PROGRESS) v2 policy attempts for a subscription.
     * Used by {@code checkAndApplyTerminalStatus} to avoid premature termination while
     * an IN_PROGRESS attempt is still being processed.
     */
    long countBySubscriptionIdAndDunningPolicyIdIsNotNullAndStatusIn(
            Long subscriptionId, Collection<DunningAttempt.DunningStatus> statuses);

    /** Global count by status — used for operational health / backlog reporting. */
    long countByStatus(DunningAttempt.DunningStatus status);

    /**
     * P4 lease recovery: finds V1 attempts that are {@code IN_PROGRESS} and whose
     * {@code lease_expires_at} has passed.
     *
     * <p>A non-null, expired lease means the node that claimed this attempt is dead.
     * The recovery service uses this query to detect and re-queue such attempts
     * regardless of whether a PI was created (complementing the null-PI recovery path).
     */
    @Query(value = """
            SELECT * FROM dunning_attempts
            WHERE dunning_policy_id IS NULL
              AND status = 'IN_PROGRESS'
              AND lease_expires_at IS NOT NULL
              AND lease_expires_at < :now
            ORDER BY lease_expires_at
            """, nativeQuery = true)
    List<DunningAttempt> findLeaseExpiredV1Attempts(@Param("now") LocalDateTime now);

    /**
     * Recovery query: finds V2 attempts stuck in {@code IN_PROGRESS} with no PI
     * (Phase A crashed before persisting the PI) and older than {@code threshold}.
     */
    @Query(value = """
            SELECT * FROM dunning_attempts
            WHERE dunning_policy_id IS NOT NULL
              AND status = 'IN_PROGRESS'
              AND pi_id IS NULL
              AND updated_at <= :threshold
            ORDER BY updated_at
            """, nativeQuery = true)
    List<DunningAttempt> findStaleInProgressV2Attempts(@Param("threshold") LocalDateTime threshold);

    /**
     * Recovery query: finds V2 attempts that are {@code IN_PROGRESS} and whose
     * {@code lease_expires_at} has passed.
     */
    @Query(value = """
            SELECT * FROM dunning_attempts
            WHERE dunning_policy_id IS NOT NULL
              AND status = 'IN_PROGRESS'
              AND lease_expires_at IS NOT NULL
              AND lease_expires_at < :now
            ORDER BY lease_expires_at
            """, nativeQuery = true)
    List<DunningAttempt> findLeaseExpiredV2Attempts(@Param("now") LocalDateTime now);

    /**
     * P4 reconciliation scan: returns recent V1 attempts updated within the given window,
     * capped at {@code limit} rows, ordered newest-first.
     *
     * <p>Used by {@code DunningReconciliationService} to check attempt-vs-execution-log
     * consistency after the normal processing window.  The cap prevents unbounded scans
     * if the table grows large.
     */
    @Query(value = """
            SELECT * FROM dunning_attempts
            WHERE dunning_policy_id IS NULL
              AND updated_at >= :since
            ORDER BY updated_at DESC
            LIMIT :limit
            """, nativeQuery = true)
    List<DunningAttempt> findRecentV1AttemptsForReconciliation(
            @Param("since") LocalDateTime since,
            @Param("limit") int limit);

    /**
     * Atomically claims a batch of due v2 dunning attempts using {@code FOR UPDATE SKIP LOCKED}.
     *
     * <p><b>Guard:</b> BusinessLockScope.DUNNING_ATTEMPT_PROCESSING
     * <p>Using {@code SKIP LOCKED} means rows that are already locked by another in-flight
     * worker transaction are skipped rather than waited on.  This gives each scheduler pod
     * a disjoint set of attempts to process, eliminating double-charge risk under
     * multi-pod deployment.
     *
     * <p>The {@code LIMIT :limit} cap prevents a single scheduler run from claiming an
     * unbounded number of rows and holding locks for too long.
     *
     * <p><b>Note:</b> This is a native query because JPQL does not support
     * {@code FOR UPDATE SKIP LOCKED}.
     */
    @Query(value = """
            SELECT * FROM dunning_attempts
            WHERE dunning_policy_id IS NOT NULL
              AND status = 'SCHEDULED'
              AND scheduled_at <= :now
            ORDER BY scheduled_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<DunningAttempt> findDueForProcessingWithSkipLocked(
            @Param("now") LocalDateTime now,
            @Param("limit") int limit);
}
