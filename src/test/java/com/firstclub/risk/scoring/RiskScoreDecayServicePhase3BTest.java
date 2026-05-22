package com.firstclub.risk.scoring;

import com.firstclub.risk.entity.RiskEvent;
import com.firstclub.risk.repository.RiskEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3B unit tests for {@link RiskScoreDecayService#refreshAllInChunks()}.
 *
 * <p>Verifies:
 * <ul>
 *   <li>Empty repository → no save calls.</li>
 *   <li>Keyset cursor advances to the last id of the previous chunk.</li>
 *   <li>Loop terminates when a partial chunk is returned.</li>
 *   <li>Chunk size passed to repository is 500.</li>
 *   <li>Decayed scores are computed and saved per chunk.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RiskScoreDecayService — Phase 3B chunked refresh")
class RiskScoreDecayServicePhase3BTest {

    @Mock private RiskEventRepository      riskEventRepository;
    @Mock private PlatformTransactionManager transactionManager;

    private RiskScoreDecayService decayService;

    @BeforeEach
    void setUp() {
        decayService = new RiskScoreDecayService(riskEventRepository, transactionManager, new SimpleMeterRegistry());
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        decayService.initTx();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static RiskEvent event(long id, int baseScore) {
        RiskEvent e = new RiskEvent();
        setField(e, "id", id);
        setField(e, "baseScore", baseScore);
        setField(e, "createdAt", LocalDateTime.now().minusDays(1));
        return e;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            var f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static List<RiskEvent> chunk(long startId, int count, int baseScore) {
        return LongStream.range(startId, startId + count)
                .mapToObj(id -> event(id, baseScore))
                .toList();
    }

    // ── tests ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Empty repository")
    class EmptyRepository {

        @Test
        @DisplayName("noEvents_noSaveCall")
        void refreshAllInChunks_noEvents_savesNothing() {
            when(riskEventRepository.findByBaseScoreIsNotNullAfterId(eq(0L), any(Pageable.class)))
                    .thenReturn(List.of());

            decayService.refreshAllInChunks();

            verify(riskEventRepository, never()).saveAll(any());
        }
    }

    @Nested
    @DisplayName("Keyset cursor pagination")
    class KeysetCursorPagination {

        @Test
        @DisplayName("partialChunk_stopAfterFirstChunk")
        void refreshAllInChunks_partialFirstChunk_callsRepositoryOnce() {
            List<RiskEvent> chunk = chunk(1L, 3, 100);  // 3 < 500 → partial
            when(riskEventRepository.findByBaseScoreIsNotNullAfterId(eq(0L), any(Pageable.class)))
                    .thenReturn(chunk);

            decayService.refreshAllInChunks();

            verify(riskEventRepository, times(1)).findByBaseScoreIsNotNullAfterId(anyLong(), any());
        }

        @Test
        @DisplayName("fullChunkThenPartial_twoRepositoryCalls")
        void refreshAllInChunks_oneFullChunkThenPartial_callsRepositoryTwice() {
            List<RiskEvent> firstChunk = chunk(1L, 500, 80);   // full
            List<RiskEvent> secondChunk = chunk(501L, 50, 80); // partial
            when(riskEventRepository.findByBaseScoreIsNotNullAfterId(eq(0L), any(Pageable.class)))
                    .thenReturn(firstChunk);
            when(riskEventRepository.findByBaseScoreIsNotNullAfterId(eq(500L), any(Pageable.class)))
                    .thenReturn(secondChunk);

            decayService.refreshAllInChunks();

            ArgumentCaptor<Long> cursorCaptor = ArgumentCaptor.forClass(Long.class);
            verify(riskEventRepository, times(2))
                    .findByBaseScoreIsNotNullAfterId(cursorCaptor.capture(), any(Pageable.class));
            assertThat(cursorCaptor.getAllValues()).containsExactly(0L, 500L);
        }

        @Test
        @DisplayName("chunkSizeIs500")
        void refreshAllInChunks_usesChunkSizeOf500() {
            when(riskEventRepository.findByBaseScoreIsNotNullAfterId(anyLong(), any(Pageable.class)))
                    .thenReturn(List.of());

            decayService.refreshAllInChunks();

            ArgumentCaptor<Pageable> pageCaptor = ArgumentCaptor.forClass(Pageable.class);
            verify(riskEventRepository).findByBaseScoreIsNotNullAfterId(anyLong(), pageCaptor.capture());
            assertThat(pageCaptor.getValue().getPageSize()).isEqualTo(500);
        }
    }

    @Nested
    @DisplayName("Score computation")
    class ScoreComputation {

        @Test
        @DisplayName("decayedScoreWrittenForEachEventInChunk")
        void refreshAllInChunks_computesAndSavesDecayedScores() {
            RiskEvent e1 = event(1L, 100);
            RiskEvent e2 = event(2L, 200);
            when(riskEventRepository.findByBaseScoreIsNotNullAfterId(eq(0L), any(Pageable.class)))
                    .thenReturn(List.of(e1, e2));

            decayService.refreshAllInChunks();

            // After refreshAllInChunks, both events should have a decayed score set
            // (exact value depends on age — just verify non-null)
            assertThat(e1.getDecayedScore()).isNotNull();
            assertThat(e2.getDecayedScore()).isNotNull();
            // Decayed score ≤ base score (monotonically decreasing over time)
            assertThat(e1.getDecayedScore()).isLessThanOrEqualTo(100);
            assertThat(e2.getDecayedScore()).isLessThanOrEqualTo(200);
        }
    }
}
