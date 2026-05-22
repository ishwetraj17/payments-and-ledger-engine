package com.firstclub.ledger.repository;

import com.firstclub.ledger.entity.LedgerEntry;
import com.firstclub.ledger.entity.LedgerReferenceType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    List<LedgerEntry> findByReferenceTypeAndReferenceId(LedgerReferenceType referenceType, Long referenceId);

    /** Phase 10: find the reversal entry for a given original entry, if one exists. */
    Optional<LedgerEntry> findByReversalOfEntryId(Long originalEntryId);

    /** Phase 10: idempotency guard — true if a reversal already exists for the given entry. */
    boolean existsByReversalOfEntryId(Long originalEntryId);

    /**
     * Acquires a pessimistic write lock (SELECT … FOR UPDATE) on the entry row.
     * Used by LedgerReversalServiceImpl to eliminate the TOCTOU race between
     * existsByReversalOfEntryId and the reversal INSERT — no other transaction can
     * insert a reversal pointing at this row until the lock is released.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM LedgerEntry e WHERE e.id = :id")
    Optional<LedgerEntry> findByIdForUpdate(@Param("id") Long id);

    // ── Phase 11: integrity-check queries ────────────────────────────────────

    /** All entries whose createdAt is in the future — should be empty in a healthy system. */
    List<LedgerEntry> findByCreatedAtAfter(java.time.LocalDateTime timestamp);

    /** All entries of a specific type — used by SettlementLedgerCompletenessChecker. */
    List<LedgerEntry> findByEntryType(com.firstclub.ledger.entity.LedgerEntryType type);
}
