package com.firstclub.platform.db.partitioning;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.YearMonth;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("PartitionMaintenanceService — partition pre-creation and health")
class PartitionMaintenanceServiceTest {

    @Mock private PartitionManager partitionManager;

    private PartitionMaintenanceService service;

    @BeforeEach
    void setUp() {
        service = new PartitionMaintenanceService(partitionManager, new SimpleMeterRegistry());
    }

    @Nested
    @DisplayName("ensureUpcomingPartitions")
    class EnsureUpcomingPartitions {

        @Test
        @DisplayName("skipsWhenNotPostgres")
        void skipsWhenNotPostgres() {
            when(partitionManager.isPostgres()).thenReturn(false);

            service.ensureUpcomingPartitions();

            verify(partitionManager, never()).ensureAllManagedPartitions(anyInt());
        }

        @Test
        @DisplayName("callsEnsureAllWithAheadMonths")
        void callsEnsureAllManagedPartitions() {
            when(partitionManager.isPostgres()).thenReturn(true);
            doNothing().when(partitionManager).ensureAllManagedPartitions(PartitionMaintenanceService.AHEAD_MONTHS);
            for (String table : PartitionManager.MANAGED_TABLES) {
                when(partitionManager.getRecordedPartitions(table)).thenReturn(List.of());
            }

            service.ensureUpcomingPartitions();

            verify(partitionManager, times(1))
                    .ensureAllManagedPartitions(PartitionMaintenanceService.AHEAD_MONTHS);
        }
    }

    @Nested
    @DisplayName("partitionCountSnapshot")
    class PartitionCountSnapshot {

        @Test
        @DisplayName("returnsZerosBeforeFirstRefresh")
        void zerosBeforeRefresh() {
            Map<String, Integer> snapshot = service.partitionCountSnapshot();
            assertThat(snapshot).isEmpty();
        }
    }

    @Nested
    @DisplayName("nextExpectedPartitionName")
    class NextExpectedPartitionName {

        @Test
        @DisplayName("returnsCorrectFormatForNextMonth")
        void correctFormat() {
            YearMonth next = YearMonth.now().plusMonths(1);
            String expected = "outbox_events_"
                    + String.format("%04d_%02d", next.getYear(), next.getMonthValue());

            when(partitionManager.resolvePartitionName("outbox_events", next))
                    .thenReturn(expected);

            String name = service.nextExpectedPartitionName("outbox_events");
            assertThat(name).isEqualTo(expected);
        }
    }
}
