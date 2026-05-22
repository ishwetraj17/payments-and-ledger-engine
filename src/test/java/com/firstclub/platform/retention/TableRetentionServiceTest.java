package com.firstclub.platform.retention;

import com.firstclub.outbox.repository.OutboxEventRepository;
import com.firstclub.platform.idempotency.IdempotencyKeyRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 4 tests for {@link TableRetentionService} keyset-cursor deletion.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("TableRetentionService — keyset cursor retention")
class TableRetentionServiceTest {

    @Mock private OutboxEventRepository    outboxEventRepository;
    @Mock private IdempotencyKeyRepository idempotencyKeyRepository;
    @Mock private PlatformTransactionManager transactionManager;

    private TableRetentionService service;

    @BeforeEach
    void setUp() {
        service = new TableRetentionService(
                outboxEventRepository, idempotencyKeyRepository,
                transactionManager, new SimpleMeterRegistry());
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service.init();
    }

    // ── outbox_events ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("purgeOldOutboxEvents")
    class PurgeOutboxEvents {

        @Test
        @DisplayName("emptyResult_noDeleteCalled")
        void purgeOldOutboxEvents_emptyResult_noDelete() {
            when(outboxEventRepository.findDoneOrFailedIdsOlderThan(any(), anyLong(), anyInt()))
                    .thenReturn(List.of());

            int deleted = service.purgeOldOutboxEvents(LocalDateTime.now().minusDays(30));

            assertThat(deleted).isZero();
            verify(outboxEventRepository, never()).deleteByIdIn(any());
        }

        @Test
        @DisplayName("singleBatch_callsDeleteOnce")
        void purgeOldOutboxEvents_singleBatch_deletesOnce() {
            List<Long> ids = List.of(1L, 2L, 3L);
            when(outboxEventRepository.findDoneOrFailedIdsOlderThan(any(), anyLong(), anyInt()))
                    .thenReturn(ids)          // first call
                    .thenReturn(List.of());   // second call — stops loop
            when(outboxEventRepository.deleteByIdIn(ids)).thenReturn(3);

            int deleted = service.purgeOldOutboxEvents(LocalDateTime.now().minusDays(30));

            assertThat(deleted).isEqualTo(3);
            verify(outboxEventRepository, times(1)).deleteByIdIn(ids);
        }

        @Test
        @DisplayName("cursorAdvancesToLastIdOfPreviousBatch")
        void purgeOldOutboxEvents_multiplePages_cursorAdvances() {
            // page1 must be exactly BATCH_SIZE (500) to trigger continuation
            List<Long> page1 = java.util.stream.LongStream.rangeClosed(1L, 500L)
                    .boxed().toList();
            List<Long> page2 = List.of(501L, 502L); // partial → loop stops
            LocalDateTime cutoff = LocalDateTime.now().minusDays(30);

            when(outboxEventRepository.findDoneOrFailedIdsOlderThan(any(), anyLong(), anyInt()))
                    .thenReturn(page1)
                    .thenReturn(page2)
                    .thenReturn(List.of());
            when(outboxEventRepository.deleteByIdIn(any())).thenReturn(500).thenReturn(2);

            int deleted = service.purgeOldOutboxEvents(cutoff);

            assertThat(deleted).isEqualTo(502);
            ArgumentCaptor<Long> cursorCaptor = ArgumentCaptor.forClass(Long.class);
            verify(outboxEventRepository, times(2))
                    .findDoneOrFailedIdsOlderThan(any(), cursorCaptor.capture(), anyInt());
            assertThat(cursorCaptor.getAllValues()).containsExactly(0L, 500L);
        }

        @Test
        @DisplayName("partialPage_stopsAfterOneBatch")
        void purgeOldOutboxEvents_partialPage_stops() {
            List<Long> partial = List.of(1L, 2L); // fewer than BATCH_SIZE=500
            when(outboxEventRepository.findDoneOrFailedIdsOlderThan(any(), anyLong(), anyInt()))
                    .thenReturn(partial);
            when(outboxEventRepository.deleteByIdIn(partial)).thenReturn(2);

            service.purgeOldOutboxEvents(LocalDateTime.now().minusDays(30));

            // Partial page → loop exits; no second find call
            verify(outboxEventRepository, times(1))
                    .findDoneOrFailedIdsOlderThan(any(), anyLong(), anyInt());
        }
    }

    // ── idempotency_keys ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("purgeExpiredIdempotencyKeys")
    class PurgeIdempotencyKeys {

        @Test
        @DisplayName("emptyResult_noDeleteCalled")
        void purgeExpiredIdempotencyKeys_noExpired_noDelete() {
            when(idempotencyKeyRepository.findExpiredKeysBefore(any(), anyString(), anyInt()))
                    .thenReturn(List.of());

            int deleted = service.purgeExpiredIdempotencyKeys(LocalDateTime.now());

            assertThat(deleted).isZero();
            verify(idempotencyKeyRepository, never()).deleteByKeyIn(any());
        }

        @Test
        @DisplayName("singleBatch_deletesAndReturnsCount")
        void purgeExpiredIdempotencyKeys_singleBatch_deletesOnce() {
            List<String> keys = List.of("m1:key1", "m1:key2");
            when(idempotencyKeyRepository.findExpiredKeysBefore(any(), anyString(), anyInt()))
                    .thenReturn(keys)
                    .thenReturn(List.of());
            when(idempotencyKeyRepository.deleteByKeyIn(keys)).thenReturn(2);

            int deleted = service.purgeExpiredIdempotencyKeys(LocalDateTime.now());

            assertThat(deleted).isEqualTo(2);
        }

        @Test
        @DisplayName("cursorAdvancesToLastKeyOfPreviousBatch")
        void purgeExpiredIdempotencyKeys_multiPage_cursorAdvances() {
            // page1 must be exactly BATCH_SIZE (500) to trigger continuation
            List<String> page1 = java.util.stream.IntStream.range(0, 500)
                    .mapToObj(i -> String.format("m1:key%04d", i))
                    .toList();
            List<String> page2 = List.of("m2:key9999"); // partial → loop stops
            when(idempotencyKeyRepository.findExpiredKeysBefore(any(), anyString(), anyInt()))
                    .thenReturn(page1)
                    .thenReturn(page2)
                    .thenReturn(List.of());
            when(idempotencyKeyRepository.deleteByKeyIn(any())).thenReturn(500).thenReturn(1);

            int deleted = service.purgeExpiredIdempotencyKeys(LocalDateTime.now());

            assertThat(deleted).isEqualTo(501);
            ArgumentCaptor<String> cursorCaptor = ArgumentCaptor.forClass(String.class);
            verify(idempotencyKeyRepository, times(2))
                    .findExpiredKeysBefore(any(), cursorCaptor.capture(), anyInt());
            assertThat(cursorCaptor.getAllValues()).containsExactly("", "m1:key0499");
        }
    }
}
