package com.firstclub.outbox.throughput;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.firstclub.outbox.entity.OutboxEvent;
import com.firstclub.outbox.repository.OutboxEventRepository;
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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("OutboxFlushCoalescer — batch event persistence")
class OutboxFlushCoalescerTest {

    @Mock private OutboxEventRepository outboxEventRepository;

    private OutboxFlushCoalescer coalescer;

    @BeforeEach
    void setUp() {
        coalescer = new OutboxFlushCoalescer(outboxEventRepository, new ObjectMapper());
        when(outboxEventRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Nested
    @DisplayName("publishAll")
    class PublishAll {

        @Test
        @DisplayName("emptyList_noSaveAllCalled")
        void emptyList_noSave() {
            int result = coalescer.publishAll(List.of());

            assertThat(result).isZero();
            verify(outboxEventRepository, never()).saveAll(anyList());
        }

        @Test
        @DisplayName("nullList_noSaveAllCalled")
        void nullList_noSave() {
            int result = coalescer.publishAll(null);

            assertThat(result).isZero();
            verify(outboxEventRepository, never()).saveAll(anyList());
        }

        @Test
        @DisplayName("singleEvent_savesOneEntity")
        void singleEvent_savesOne() {
            List<OutboxFlushCoalescer.EventTuple> events = List.of(
                    new OutboxFlushCoalescer.EventTuple("PAYMENT_CREATED", "payload1")
            );

            int result = coalescer.publishAll(events);

            assertThat(result).isEqualTo(1);
            verify(outboxEventRepository, times(1)).saveAll(anyList());
        }

        @Test
        @DisplayName("batchOf100_singleSaveAllCall")
        void batchOf100_singleSaveAll() {
            List<OutboxFlushCoalescer.EventTuple> events = new java.util.ArrayList<>();
            for (int i = 0; i < 100; i++) {
                events.add(new OutboxFlushCoalescer.EventTuple("PAYMENT_CREATED", "p" + i));
            }

            int result = coalescer.publishAll(events);

            assertThat(result).isEqualTo(100);
            ArgumentCaptor<List<OutboxEvent>> captor = ArgumentCaptor.forClass(List.class);
            verify(outboxEventRepository, times(1)).saveAll(captor.capture());
            assertThat(captor.getValue()).hasSize(100);
        }

        @Test
        @DisplayName("unserializablePayload_throwsIllegalArgument")
        void unserializablePayload_throws() {
            Object unserializable = new Object() {
                public Object self = this;
            };
            List<OutboxFlushCoalescer.EventTuple> events = List.of(
                    new OutboxFlushCoalescer.EventTuple("BROKEN", unserializable)
            );

            assertThatThrownBy(() -> coalescer.publishAll(events))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("BROKEN");
        }

        @Test
        @DisplayName("allEntitiesHaveStatusNEW")
        void allEntitiesStatusIsNew() {
            List<OutboxFlushCoalescer.EventTuple> events = List.of(
                    new OutboxFlushCoalescer.EventTuple("A", "p1"),
                    new OutboxFlushCoalescer.EventTuple("B", "p2")
            );

            coalescer.publishAll(events);

            ArgumentCaptor<List<OutboxEvent>> captor = ArgumentCaptor.forClass(List.class);
            verify(outboxEventRepository).saveAll(captor.capture());
            captor.getValue().forEach(e ->
                    assertThat(e.getStatus()).isEqualTo(OutboxEvent.OutboxEventStatus.NEW));
        }
    }
}
