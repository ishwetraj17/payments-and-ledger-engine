package com.firstclub.outbox.ordering;

import com.firstclub.outbox.entity.OutboxEvent;
import com.firstclub.outbox.repository.OutboxEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxPrioritySelectorTest {

    @Mock OutboxEventRepository repository;

    OutboxPrioritySelector selector;

    @BeforeEach
    void setUp() {
        selector = new OutboxPrioritySelector(repository);
    }

    private OutboxEvent event(Long id) {
        return OutboxEvent.builder().id(id).build();
    }

    @Test
    void selectAndLockBatch_allFresh_noRetryQuery() {
        List<OutboxEvent> fresh = List.of(event(1L), event(2L), event(3L));
        when(repository.findAndLockFreshEvents(any(), eq(3))).thenReturn(fresh);

        List<OutboxEvent> result = selector.selectAndLockBatch(3);

        assertThat(result).hasSize(3).containsExactlyElementsOf(fresh);
        verify(repository, never()).findAndLockRetryEvents(any(), anyInt());
    }

    @Test
    void selectAndLockBatch_noFreshEvents_fillsWithRetries() {
        List<OutboxEvent> retries = List.of(event(10L), event(11L));
        when(repository.findAndLockFreshEvents(any(), eq(5))).thenReturn(List.of());
        when(repository.findAndLockRetryEvents(any(), eq(5))).thenReturn(retries);

        List<OutboxEvent> result = selector.selectAndLockBatch(5);

        assertThat(result).hasSize(2).containsExactlyElementsOf(retries);
    }

    @Test
    void selectAndLockBatch_partialFresh_remainingFilledByRetries() {
        List<OutboxEvent> fresh   = List.of(event(1L));
        List<OutboxEvent> retries = List.of(event(20L), event(21L));
        when(repository.findAndLockFreshEvents(any(), eq(3))).thenReturn(fresh);
        when(repository.findAndLockRetryEvents(any(), eq(2))).thenReturn(retries);

        List<OutboxEvent> result = selector.selectAndLockBatch(3);

        assertThat(result).hasSize(3);
        assertThat(result.get(0).getId()).isEqualTo(1L);
        assertThat(result.get(1).getId()).isEqualTo(20L);
        assertThat(result.get(2).getId()).isEqualTo(21L);
    }

    @Test
    void selectAndLockBatch_freshFillsEntireBatch_retryQueriedWithZeroRemaining() {
        List<OutboxEvent> fresh = List.of(event(1L), event(2L));
        when(repository.findAndLockFreshEvents(any(), eq(2))).thenReturn(fresh);

        List<OutboxEvent> result = selector.selectAndLockBatch(2);

        assertThat(result).hasSize(2);
        // remaining = 0, so retry query must never be called
        verify(repository, never()).findAndLockRetryEvents(any(), anyInt());
    }

    @Test
    void selectAndLockBatch_emptyQueues_returnsEmptyList() {
        when(repository.findAndLockFreshEvents(any(), eq(10))).thenReturn(List.of());
        when(repository.findAndLockRetryEvents(any(), eq(10))).thenReturn(List.of());

        List<OutboxEvent> result = selector.selectAndLockBatch(10);

        assertThat(result).isEmpty();
    }

    @Test
    void selectAndLockBatch_freshOrderPreservedBeforeRetries() {
        List<OutboxEvent> fresh   = List.of(event(100L), event(101L));
        List<OutboxEvent> retries = List.of(event(200L), event(201L));
        when(repository.findAndLockFreshEvents(any(), eq(4))).thenReturn(fresh);
        when(repository.findAndLockRetryEvents(any(), eq(2))).thenReturn(retries);

        List<OutboxEvent> result = selector.selectAndLockBatch(4);

        assertThat(result).extracting(OutboxEvent::getId)
                .containsExactly(100L, 101L, 200L, 201L);
    }

    @Test
    void selectAndLockBatch_remainingIsPassedCorrectlyToRetryQuery() {
        when(repository.findAndLockFreshEvents(any(), eq(10))).thenReturn(List.of(event(1L), event(2L)));
        when(repository.findAndLockRetryEvents(any(), eq(8))).thenReturn(List.of());

        selector.selectAndLockBatch(10);

        verify(repository).findAndLockRetryEvents(any(LocalDateTime.class), eq(8));
    }
}
