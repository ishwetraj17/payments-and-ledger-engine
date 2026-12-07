package com.firstclub.ledger.repository;

import com.firstclub.ledger.entity.LedgerBalanceSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface LedgerBalanceSnapshotRepository extends JpaRepository<LedgerBalanceSnapshot, Long> {

    /**
     * Returns the most recent snapshot for an account (highest snapshotEntryId).
     */
    @Query("SELECT s FROM LedgerCompactionSnapshot s WHERE s.accountId = :accountId ORDER BY s.snapshotEntryId DESC")
    Optional<LedgerBalanceSnapshot> findLatestByAccountId(@Param("accountId") Long accountId);

    /**
     * Returns all account IDs that have at least one ledger line — used by the
     * compaction scheduler to enumerate accounts needing a snapshot refresh.
     */
    @Query(value = "SELECT DISTINCT ll.account_id FROM ledger_lines ll ORDER BY ll.account_id ASC LIMIT :limit OFFSET :offset",
           nativeQuery = true)
    List<Long> findDistinctAccountIds(@Param("limit") int limit, @Param("offset") int offset);
}
