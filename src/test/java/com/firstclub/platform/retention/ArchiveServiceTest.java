package com.firstclub.platform.retention;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ArchiveService — archival run recording")
class ArchiveServiceTest {

    @Mock private TableRetentionService  retentionService;
    @Mock private ArchiveRunRepository   archiveRunRepository;
    @Mock private PlatformTransactionManager transactionManager;

    private ArchiveService service;

    @BeforeEach
    void setUp() {
        service = new ArchiveService(retentionService, archiveRunRepository, transactionManager);
        service.init();
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(archiveRunRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Nested
    @DisplayName("archiveOutboxEvents")
    class ArchiveOutboxEvents {

        @Test
        @DisplayName("returnsDeletedCountOnSuccess")
        void returnsDeletedCountOnSuccess() {
            when(retentionService.purgeOldOutboxEvents(any())).thenReturn(1500);

            int result = service.archiveOutboxEvents(LocalDateTime.now().minusDays(90));

            assertThat(result).isEqualTo(1500);
        }

        @Test
        @DisplayName("persistsRunRecordWithCompletedState")
        void persistsCompletedRun() {
            when(retentionService.purgeOldOutboxEvents(any())).thenReturn(42);

            service.archiveOutboxEvents(LocalDateTime.now().minusDays(90));

            ArgumentCaptor<ArchiveRunEntity> captor = ArgumentCaptor.forClass(ArchiveRunEntity.class);
            verify(archiveRunRepository, times(2)).save(captor.capture());

            ArchiveRunEntity finalRun = captor.getAllValues().get(1);
            assertThat(finalRun.getRunState()).isEqualTo("COMPLETED");
            assertThat(finalRun.getRowsDeleted()).isEqualTo(42);
            assertThat(finalRun.getTableName()).isEqualTo("outbox_events");
        }

        @Test
        @DisplayName("persistsFailedRunOnException")
        void persistsFailedRunOnException() {
            when(retentionService.purgeOldOutboxEvents(any()))
                    .thenThrow(new RuntimeException("db error"));

            int result = service.archiveOutboxEvents(LocalDateTime.now().minusDays(90));

            assertThat(result).isZero();
            ArgumentCaptor<ArchiveRunEntity> captor = ArgumentCaptor.forClass(ArchiveRunEntity.class);
            verify(archiveRunRepository, times(2)).save(captor.capture());

            ArchiveRunEntity failedRun = captor.getAllValues().get(1);
            assertThat(failedRun.getRunState()).isEqualTo("FAILED");
            assertThat(failedRun.getErrorMessage()).contains("db error");
        }
    }
}
