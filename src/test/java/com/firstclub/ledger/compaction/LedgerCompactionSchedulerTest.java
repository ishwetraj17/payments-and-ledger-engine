package com.firstclub.ledger.compaction;

import com.firstclub.ledger.repository.LedgerBalanceSnapshotRepository;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LedgerCompactionSchedulerTest {

    @Mock LedgerCompactionService          compactionService;
    @Mock LedgerBalanceSnapshotRepository  snapshotRepository;
    @Mock PrimaryOnlySchedulerGuard        primaryOnlyGuard;
    @Mock SchedulerLockService             schedulerLockService;
    @Mock SchedulerMetrics                 schedulerMetrics;

    LedgerCompactionScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new LedgerCompactionScheduler(
                compactionService, snapshotRepository,
                primaryOnlyGuard, schedulerLockService, schedulerMetrics);
        scheduler.batchSize = 100;
        scheduler.maxAccountsPerRun = 1000;
        doAnswer(inv -> { ((Runnable) inv.getArgument(1)).run(); return null; })
                .when(schedulerMetrics).run(any(), any());
    }

    @Test
    void runCompaction_skipsWhenGuardDenies() {
        when(primaryOnlyGuard.canRunScheduler(any())).thenReturn(false);

        scheduler.runCompaction();

        verify(schedulerMetrics).recordSkip(any());
        verify(snapshotRepository, never()).findDistinctAccountIds(anyInt(), anyInt());
    }

    @Test
    void runCompaction_skipsWhenLockNotAcquired() {
        when(primaryOnlyGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

        scheduler.runCompaction();

        verify(schedulerMetrics).recordSkip(any());
        verify(snapshotRepository, never()).findDistinctAccountIds(anyInt(), anyInt());
    }

    @Test
    void runCompaction_noAccounts_doesNotCallCompactionService() {
        when(primaryOnlyGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
        when(snapshotRepository.findDistinctAccountIds(anyInt(), anyInt())).thenReturn(List.of());

        scheduler.runCompaction();

        verify(compactionService, never()).compactAccount(any());
    }

    @Test
    void runCompaction_compactsEachAccountInBatch() {
        when(primaryOnlyGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
        when(snapshotRepository.findDistinctAccountIds(anyInt(), anyInt()))
                .thenReturn(List.of(1L, 2L, 3L))
                .thenReturn(List.of());

        scheduler.runCompaction();

        verify(compactionService).compactAccount(1L);
        verify(compactionService).compactAccount(2L);
        verify(compactionService).compactAccount(3L);
    }

    @Test
    void runCompaction_swallowsExceptionForSingleAccount() {
        when(primaryOnlyGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
        when(snapshotRepository.findDistinctAccountIds(anyInt(), anyInt()))
                .thenReturn(List.of(1L, 2L))
                .thenReturn(List.of());
        when(compactionService.compactAccount(1L)).thenThrow(new RuntimeException("db error"));

        scheduler.runCompaction(); // should not throw

        verify(compactionService).compactAccount(2L); // 2 still processed
    }
}
