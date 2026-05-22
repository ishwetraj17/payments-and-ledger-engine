package com.firstclub.ledger.compaction;

import com.firstclub.ledger.entity.LedgerBalanceSnapshot;
import com.firstclub.ledger.entity.LineDirection;
import com.firstclub.ledger.repository.LedgerBalanceSnapshotRepository;
import com.firstclub.ledger.repository.LedgerLineRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LedgerCompactionServiceTest {

    @Mock LedgerLineRepository           ledgerLineRepository;
    @Mock LedgerBalanceSnapshotRepository snapshotRepository;

    SimpleMeterRegistry registry;
    LedgerCompactionService service;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        service = new LedgerCompactionService(ledgerLineRepository, snapshotRepository, registry);
        service.minNewEntries = 100;
        service.registerMetrics();
    }

    @Test
    void compactAccount_noLines_returnsFalse() {
        when(snapshotRepository.findLatestByAccountId(1L)).thenReturn(Optional.empty());
        when(ledgerLineRepository.findMaxEntryIdByAccountId(1L)).thenReturn(Optional.empty());

        boolean result = service.compactAccount(1L);

        assertThat(result).isFalse();
        verify(snapshotRepository, never()).save(any());
    }

    @Test
    void compactAccount_insufficientNewEntries_skips() {
        // Snapshot exists at entry 900, max is 950 — only 50 new entries (< 100 threshold)
        LedgerBalanceSnapshot prior = snapshot(1L, 900L, "100.00", "80.00");
        when(snapshotRepository.findLatestByAccountId(1L)).thenReturn(Optional.of(prior));
        when(ledgerLineRepository.findMaxEntryIdByAccountId(1L)).thenReturn(Optional.of(950L));

        boolean result = service.compactAccount(1L);

        assertThat(result).isFalse();
        verify(snapshotRepository, never()).save(any());
        assertThat(registry.find("ledger.compaction.snapshots.skipped.total").counter().count()).isEqualTo(1.0);
    }

    @Test
    void compactAccount_firstSnapshot_createsWithCorrectTotals() {
        when(snapshotRepository.findLatestByAccountId(1L)).thenReturn(Optional.empty());
        when(ledgerLineRepository.findMaxEntryIdByAccountId(1L)).thenReturn(Optional.of(200L));
        when(ledgerLineRepository.sumByAccountIdAndDirectionAfterEntry(eq(1L), eq(LineDirection.DEBIT), eq(0L)))
                .thenReturn(new BigDecimal("500.00"));
        when(ledgerLineRepository.sumByAccountIdAndDirectionAfterEntry(eq(1L), eq(LineDirection.CREDIT), eq(0L)))
                .thenReturn(new BigDecimal("300.00"));
        when(snapshotRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        boolean result = service.compactAccount(1L);

        assertThat(result).isTrue();
        ArgumentCaptor<LedgerBalanceSnapshot> captor = ArgumentCaptor.forClass(LedgerBalanceSnapshot.class);
        verify(snapshotRepository).save(captor.capture());

        LedgerBalanceSnapshot saved = captor.getValue();
        assertThat(saved.getSnapshotEntryId()).isEqualTo(200L);
        assertThat(saved.getBalanceDebit()).isEqualByComparingTo("500.00");
        assertThat(saved.getBalanceCredit()).isEqualByComparingTo("300.00");
        assertThat(registry.find("ledger.compaction.snapshots.created.total").counter().count()).isEqualTo(1.0);
    }

    @Test
    void compactAccount_existingSnapshot_addsDeltaToAccumulated() {
        LedgerBalanceSnapshot prior = snapshot(1L, 100L, "1000.00", "800.00");
        when(snapshotRepository.findLatestByAccountId(1L)).thenReturn(Optional.of(prior));
        when(ledgerLineRepository.findMaxEntryIdByAccountId(1L)).thenReturn(Optional.of(250L)); // 150 new entries
        when(ledgerLineRepository.sumByAccountIdAndDirectionAfterEntry(eq(1L), eq(LineDirection.DEBIT), eq(100L)))
                .thenReturn(new BigDecimal("200.00"));
        when(ledgerLineRepository.sumByAccountIdAndDirectionAfterEntry(eq(1L), eq(LineDirection.CREDIT), eq(100L)))
                .thenReturn(new BigDecimal("150.00"));
        when(snapshotRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.compactAccount(1L);

        ArgumentCaptor<LedgerBalanceSnapshot> captor = ArgumentCaptor.forClass(LedgerBalanceSnapshot.class);
        verify(snapshotRepository).save(captor.capture());

        LedgerBalanceSnapshot saved = captor.getValue();
        assertThat(saved.getBalanceDebit()).isEqualByComparingTo("1200.00");
        assertThat(saved.getBalanceCredit()).isEqualByComparingTo("950.00");
        assertThat(saved.getSnapshotEntryId()).isEqualTo(250L);
    }

    private static LedgerBalanceSnapshot snapshot(Long accountId, Long entryId, String debit, String credit) {
        return LedgerBalanceSnapshot.builder()
                .accountId(accountId)
                .snapshotEntryId(entryId)
                .balanceDebit(new BigDecimal(debit))
                .balanceCredit(new BigDecimal(credit))
                .build();
    }
}
