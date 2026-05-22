package com.firstclub.outbox.ordering;

import com.firstclub.outbox.repository.OutboxEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxAggregateSequencerTest {

    @Mock OutboxEventRepository repository;

    OutboxAggregateSequencer sequencer;

    @BeforeEach
    void setUp() {
        sequencer = new OutboxAggregateSequencer(repository);
    }

    @Test
    void nextSequence_noExistingEvents_returnsOne() {
        when(repository.findMaxAggregateSequence("Subscription", "sub-1"))
                .thenReturn(Optional.empty());

        assertThat(sequencer.nextSequence("Subscription", "sub-1")).isEqualTo(1L);
    }

    @Test
    void nextSequence_existingMaxFive_returnsSix() {
        when(repository.findMaxAggregateSequence("Subscription", "sub-1"))
                .thenReturn(Optional.of(5L));

        assertThat(sequencer.nextSequence("Subscription", "sub-1")).isEqualTo(6L);
    }

    @Test
    void nextSequence_existingMaxOne_returnsTwo() {
        when(repository.findMaxAggregateSequence("Payment", "pay-99"))
                .thenReturn(Optional.of(1L));

        assertThat(sequencer.nextSequence("Payment", "pay-99")).isEqualTo(2L);
    }

    @Test
    void nextSequence_largeMax_incrementsByOne() {
        when(repository.findMaxAggregateSequence("Invoice", "inv-42"))
                .thenReturn(Optional.of(999_999L));

        assertThat(sequencer.nextSequence("Invoice", "inv-42")).isEqualTo(1_000_000L);
    }

    @Test
    void nextSequence_differentAggregateTypes_isolatedCounters() {
        when(repository.findMaxAggregateSequence("Subscription", "id-1"))
                .thenReturn(Optional.of(3L));
        when(repository.findMaxAggregateSequence("Payment", "id-1"))
                .thenReturn(Optional.empty());

        assertThat(sequencer.nextSequence("Subscription", "id-1")).isEqualTo(4L);
        assertThat(sequencer.nextSequence("Payment",      "id-1")).isEqualTo(1L);
    }

    @Test
    void nextSequence_sameTypeDifferentIds_isolatedCounters() {
        when(repository.findMaxAggregateSequence("Subscription", "sub-A"))
                .thenReturn(Optional.of(10L));
        when(repository.findMaxAggregateSequence("Subscription", "sub-B"))
                .thenReturn(Optional.of(2L));

        assertThat(sequencer.nextSequence("Subscription", "sub-A")).isEqualTo(11L);
        assertThat(sequencer.nextSequence("Subscription", "sub-B")).isEqualTo(3L);
    }
}
