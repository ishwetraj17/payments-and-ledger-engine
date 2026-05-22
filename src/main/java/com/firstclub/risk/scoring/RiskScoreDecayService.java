package com.firstclub.risk.scoring;

import com.firstclub.risk.entity.RiskEvent;
import com.firstclub.risk.repository.RiskEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Applies time-based half-life decay to risk scores.
 *
 * <p>Formula: {@code decayedScore = baseScore × 0.5^(ageHours / halfLifeHours)}
 *
 * <p>At age 0 h the score equals the base. At age == halfLifeHours the score
 * is halved. Default half-life is 72 hours.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RiskScoreDecayService {

    /** Default half-life: score halves every 72 hours. */
    public static final double DEFAULT_HALF_LIFE_HOURS = 72.0;

    private static final int DECAY_CHUNK_SIZE = 500;

    private final RiskEventRepository        riskEventRepository;
    private final PlatformTransactionManager transactionManager;
    private final MeterRegistry              meterRegistry;

    private TransactionTemplate readTx;
    private TransactionTemplate writeTx;

    @PostConstruct
    void initTx() {
        readTx = new TransactionTemplate(transactionManager);
        readTx.setReadOnly(true);
        writeTx = new TransactionTemplate(transactionManager);
        writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    /**
     * Compute the decayed score for a single base score given the age of the event.
     *
     * @param baseScore       raw score assigned at evaluation time
     * @param eventCreatedAt  when the event was originally recorded
     * @param halfLifeHours   half-life in hours (must be > 0)
     * @return decayed score (always >= 0, rounded to nearest int)
     */
    public int decayedScore(int baseScore, LocalDateTime eventCreatedAt, double halfLifeHours) {
        if (halfLifeHours <= 0) {
            throw new IllegalArgumentException("halfLifeHours must be positive, got: " + halfLifeHours);
        }
        double ageHours = Duration.between(eventCreatedAt, LocalDateTime.now()).toMinutes() / 60.0;
        if (ageHours < 0) {
            ageHours = 0;
        }
        double factor = Math.pow(0.5, ageHours / halfLifeHours);
        return Math.max(0, (int) Math.round(baseScore * factor));
    }

    /**
     * Convenience overload using the default 72-hour half-life.
     */
    public int decayedScore(int baseScore, LocalDateTime eventCreatedAt) {
        return decayedScore(baseScore, eventCreatedAt, DEFAULT_HALF_LIFE_HOURS);
    }

    /**
     * Iterates over all scored risk events using keyset pagination and refreshes
     * {@code decayedScore} in chunks of {@value #DECAY_CHUNK_SIZE}.  Each chunk
     * is read and written in its own short transaction, so no single transaction
     * holds an unbounded result set or locks the table for the full run duration.
     *
     * <p>NOT_SUPPORTED means no ambient connection is held between chunks — the
     * scheduler's parked connection (holding the advisory lock) is the only one
     * occupied during the iteration loop.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void refreshAllInChunks() {
        Timer.Sample batchTimer = Timer.start(meterRegistry);
        long[] cursor = {0L};
        int totalUpdated = 0;
        int chunkSize;

        do {
            final long afterId = cursor[0];
            List<RiskEvent> chunk = readTx.execute(s ->
                    riskEventRepository.findByBaseScoreIsNotNullAfterId(
                            afterId, PageRequest.of(0, DECAY_CHUNK_SIZE)));
            if (chunk == null || chunk.isEmpty()) {
                break;
            }
            // Pure CPU — compute decayed scores outside any transaction
            for (RiskEvent event : chunk) {
                event.setDecayedScore(decayedScore(event.getBaseScore(), event.getCreatedAt()));
            }
            final List<RiskEvent> toSave = chunk;
            writeTx.executeWithoutResult(s -> riskEventRepository.saveAll(toSave));
            chunkSize = chunk.size();
            totalUpdated += chunkSize;
            cursor[0] = chunk.get(chunkSize - 1).getId();
        } while (chunkSize >= DECAY_CHUNK_SIZE);

        batchTimer.stop(meterRegistry.timer("scheduler.batch.duration", "scheduler", "risk-score-decay"));
        meterRegistry.counter("scheduler.batch.items", "scheduler", "risk-score-decay").increment(totalUpdated);
        if (totalUpdated > 0) {
            log.debug("refreshAllInChunks: refreshed decayed scores for {} risk event(s)", totalUpdated);
        }
    }

    /**
     * Recompute and persist {@code decayedScore} for every event in the list
     * whose {@code baseScore} is non-null. Events without a {@code baseScore}
     * are skipped.
     *
     * @param events the events to update
     * @return the events after save (same list, mutated in-place)
     */
    @Transactional
    public List<RiskEvent> decayAll(List<RiskEvent> events) {
        int updated = 0;
        for (RiskEvent event : events) {
            if (event.getBaseScore() == null) {
                continue;
            }
            int fresh = decayedScore(event.getBaseScore(), event.getCreatedAt());
            event.setDecayedScore(fresh);
            updated++;
        }
        if (updated > 0) {
            riskEventRepository.saveAll(events);
            log.debug("Refreshed decayed scores for {} risk events", updated);
        }
        return events;
    }
}
