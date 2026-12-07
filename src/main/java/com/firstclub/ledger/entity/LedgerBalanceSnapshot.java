package com.firstclub.ledger.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Stores a periodic balance checkpoint for a ledger account.
 *
 * <p>The snapshot captures cumulative debit and credit totals up to and including
 * {@code snapshotEntryId}.  Balance queries can sum only ledger lines with
 * {@code entry_id > snapshotEntryId} and add the snapshot totals, avoiding a
 * full table scan from the beginning of time.
 */
@Entity(name = "LedgerCompactionSnapshot")
@Table(name = "ledger_balance_compaction_snapshots")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LedgerBalanceSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long accountId;

    /** Maximum ledger_lines.entry_id included in this snapshot. */
    @Column(nullable = false)
    private Long snapshotEntryId;

    @Column(nullable = false, precision = 19, scale = 4)
    @Builder.Default
    private BigDecimal balanceDebit = BigDecimal.ZERO;

    @Column(nullable = false, precision = 19, scale = 4)
    @Builder.Default
    private BigDecimal balanceCredit = BigDecimal.ZERO;

    @Column(nullable = false)
    @Builder.Default
    private LocalDateTime snapshottedAt = LocalDateTime.now();
}
