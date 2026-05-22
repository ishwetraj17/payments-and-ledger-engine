package com.firstclub.ledger.compaction;

import com.firstclub.ledger.entity.LedgerBalanceSnapshot;
import com.firstclub.ledger.entity.LineDirection;
import com.firstclub.ledger.repository.LedgerBalanceSnapshotRepository;
import com.firstclub.ledger.repository.LedgerLineRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Computes and persists periodic balance snapshots for ledger accounts.
 *
 * <h3>Compaction algorithm</h3>
 * <ol>
 *   <li>Find the latest existing snapshot for the account (if any).</li>
 *   <li>Find the current max entry_id for that account — this becomes the new
 *       snapshot's high-water mark.</li>
 *   <li>Sum debit and credit lines with entry_id > prior snapshot (or 0 if none).</li>
 *   <li>Add incremental totals to prior snapshot totals to produce new running totals.</li>
 *   <li>Persist the new snapshot with {@code PROPAGATION_REQUIRES_NEW} so each
 *       account snapshot is committed independently.</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LedgerCompactionService {

    private final LedgerLineRepository            ledgerLineRepository;
    private final LedgerBalanceSnapshotRepository snapshotRepository;
    private final MeterRegistry                   meterRegistry;

    @Value("${app.ledger.compaction.min-new-entries:100}")
    int minNewEntries = 100;

    private Counter snapshotsCreated;
    private Counter snapshotsSkipped;

    @PostConstruct
    void registerMetrics() {
        snapshotsCreated = Counter.builder("ledger.compaction.snapshots.created.total")
                .description("Ledger balance snapshots created by the compaction service")
                .register(meterRegistry);
        snapshotsSkipped = Counter.builder("ledger.compaction.snapshots.skipped.total")
                .description("Accounts skipped during compaction (insufficient new entries)")
                .register(meterRegistry);
    }

    /**
     * Compacts the balance history for one account. No-ops if there are fewer
     * than {@code app.ledger.compaction.min-new-entries} since the last snapshot.
     *
     * @param accountId ledger account to compact
     * @return true if a new snapshot was written
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean compactAccount(Long accountId) {
        Optional<LedgerBalanceSnapshot> latest = snapshotRepository.findLatestByAccountId(accountId);
        long afterEntryId = latest.map(LedgerBalanceSnapshot::getSnapshotEntryId).orElse(0L);

        Optional<Long> maxEntry = ledgerLineRepository.findMaxEntryIdByAccountId(accountId);
        if (maxEntry.isEmpty()) {
            return false;
        }

        long currentMaxEntry = maxEntry.get();
        long newEntries = currentMaxEntry - afterEntryId;

        if (newEntries < minNewEntries) {
            snapshotsSkipped.increment();
            return false;
        }

        BigDecimal priorDebit  = latest.map(LedgerBalanceSnapshot::getBalanceDebit).orElse(BigDecimal.ZERO);
        BigDecimal priorCredit = latest.map(LedgerBalanceSnapshot::getBalanceCredit).orElse(BigDecimal.ZERO);

        BigDecimal deltaDebit  = ledgerLineRepository.sumByAccountIdAndDirectionAfterEntry(
                accountId, LineDirection.DEBIT, afterEntryId);
        BigDecimal deltaCredit = ledgerLineRepository.sumByAccountIdAndDirectionAfterEntry(
                accountId, LineDirection.CREDIT, afterEntryId);

        LedgerBalanceSnapshot snapshot = LedgerBalanceSnapshot.builder()
                .accountId(accountId)
                .snapshotEntryId(currentMaxEntry)
                .balanceDebit(priorDebit.add(deltaDebit))
                .balanceCredit(priorCredit.add(deltaCredit))
                .build();
        snapshotRepository.save(snapshot);
        snapshotsCreated.increment();
        log.debug("[LEDGER-COMPACT] account={} snapshotEntryId={} debit={} credit={}",
                accountId, currentMaxEntry, snapshot.getBalanceDebit(), snapshot.getBalanceCredit());
        return true;
    }
}
