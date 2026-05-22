package com.firstclub.platform.idempotency.service;

import com.firstclub.platform.idempotency.IdempotencyCheckpointEntity;
import com.firstclub.platform.idempotency.IdempotencyCheckpointRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IdempotencyCheckpointServiceTest {

    @Mock IdempotencyCheckpointRepository repository;

    IdempotencyCheckpointService service;

    @BeforeEach
    void setUp() {
        service = new IdempotencyCheckpointService(repository);
    }

    @Test
    void record_persistsEntityWithAllFields() {
        IdempotencyCheckpointEntity saved = IdempotencyCheckpointEntity.builder().id(1L).build();
        when(repository.save(any())).thenReturn(saved);

        IdempotencyCheckpointEntity result = service.record(
                "merch-1", "key-abc",
                "CREATE_SUBSCRIPTION", "SUBSCRIPTION_SAVED", "SUCCESS",
                "Subscription", 42L, "{\"plan\":\"PRO\"}");

        assertThat(result.getId()).isEqualTo(1L);

        ArgumentCaptor<IdempotencyCheckpointEntity> cap =
                ArgumentCaptor.forClass(IdempotencyCheckpointEntity.class);
        verify(repository).save(cap.capture());
        IdempotencyCheckpointEntity entity = cap.getValue();
        assertThat(entity.getMerchantId()).isEqualTo("merch-1");
        assertThat(entity.getIdempotencyKey()).isEqualTo("key-abc");
        assertThat(entity.getOperationType()).isEqualTo("CREATE_SUBSCRIPTION");
        assertThat(entity.getStepName()).isEqualTo("SUBSCRIPTION_SAVED");
        assertThat(entity.getStepStatus()).isEqualTo("SUCCESS");
        assertThat(entity.getResourceType()).isEqualTo("Subscription");
        assertThat(entity.getResourceId()).isEqualTo(42L);
        assertThat(entity.getPayloadJson()).isEqualTo("{\"plan\":\"PRO\"}");
    }

    @Test
    void record_nullOptionalFields_persists() {
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.record("merch-1", "key-abc", "OP", "STEP", "SUCCESS", null, null, null);

        ArgumentCaptor<IdempotencyCheckpointEntity> cap =
                ArgumentCaptor.forClass(IdempotencyCheckpointEntity.class);
        verify(repository).save(cap.capture());
        assertThat(cap.getValue().getResourceType()).isNull();
        assertThat(cap.getValue().getResourceId()).isNull();
        assertThat(cap.getValue().getPayloadJson()).isNull();
    }

    @Test
    void getForKey_delegatesToRepository() {
        List<IdempotencyCheckpointEntity> checkpoints = List.of(
                IdempotencyCheckpointEntity.builder().stepName("STEP_A").build(),
                IdempotencyCheckpointEntity.builder().stepName("STEP_B").build());
        when(repository.findByMerchantIdAndIdempotencyKeyOrderByCreatedAt("merch-1", "key-abc"))
                .thenReturn(checkpoints);

        List<IdempotencyCheckpointEntity> result = service.getForKey("merch-1", "key-abc");

        assertThat(result).hasSize(2);
        assertThat(result.get(0).getStepName()).isEqualTo("STEP_A");
        assertThat(result.get(1).getStepName()).isEqualTo("STEP_B");
    }

    @Test
    void getForKey_noCheckpoints_returnsEmptyList() {
        when(repository.findByMerchantIdAndIdempotencyKeyOrderByCreatedAt(any(), any()))
                .thenReturn(List.of());

        assertThat(service.getForKey("merch-1", "key-xyz")).isEmpty();
    }

    @Test
    void getForKey_correctKeyPassedToRepository() {
        when(repository.findByMerchantIdAndIdempotencyKeyOrderByCreatedAt("merch-2", "key-def"))
                .thenReturn(List.of());

        service.getForKey("merch-2", "key-def");

        verify(repository).findByMerchantIdAndIdempotencyKeyOrderByCreatedAt("merch-2", "key-def");
    }

    @Test
    void record_returnsRepositorySavedEntity() {
        IdempotencyCheckpointEntity persisted = IdempotencyCheckpointEntity.builder()
                .id(99L).stepStatus("SUCCESS").build();
        when(repository.save(any())).thenReturn(persisted);

        IdempotencyCheckpointEntity result = service.record(
                "m", "k", "OP", "STEP", "SUCCESS", null, null, null);

        assertThat(result).isSameAs(persisted);
    }
}
