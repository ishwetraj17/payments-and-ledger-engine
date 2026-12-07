package com.shwetraj.ledger.reversal;

import com.shwetraj.ledger.LedgerEntryFactory;
import com.shwetraj.ledger.LedgerPostingPolicy;
import com.shwetraj.ledger.dto.LedgerLineRequest;
import com.shwetraj.ledger.entity.LedgerAccount;
import com.shwetraj.ledger.entity.LedgerEntry;
import com.shwetraj.ledger.entity.LedgerLine;
import com.shwetraj.ledger.repository.LedgerAccountRepository;
import com.shwetraj.ledger.repository.LedgerEntryRepository;
import com.shwetraj.ledger.repository.LedgerLineRepository;
import com.shwetraj.ledger.service.LedgerService;
import com.shwetraj.membership.exception.MembershipException;
import com.shwetraj.platform.logging.MdcUtil;
import com.shwetraj.platform.logging.StructuredLogFields;
import com.shwetraj.platform.metrics.FinancialIntegrityMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Phase 10 — Reversal-only correction model implementation.
 *
 * <h3>Reversal algorithm</h3>
 * <ol>
 *   <li>Load the original {@link LedgerEntry} (404 if missing).</li>
 *   <li>Validate via {@link LedgerPostingPolicy}: reason non-blank, not already reversed,
 *       not reversing a REVERSAL.</li>
 *   <li>Load all {@link LedgerLine}s of the original entry.</li>
 *   <li>Look up account names by id (needed by {@link LedgerService#postReversalEntry}).</li>
 *   <li>Build mirrored lines with flipped directions via {@link LedgerEntryFactory}.</li>
 *   <li>Persist via {@link LedgerService#postReversalEntry} (enforces balance +
 *       {@link com.shwetraj.ledger.guard.ImmutableLedgerGuard}).</li>
 * </ol>
 *
 * <h3>Duplicate reversal policy</h3>
 * Each entry can be reversed <strong>at most once</strong>.
 * {@code existsByReversalOfEntryId(originalId)} prevents a second reversal.
 * If the reversal entry itself was wrong, reverse the reversal entry.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LedgerReversalServiceImpl implements LedgerReversalService {

    private final LedgerEntryRepository      entryRepository;
    private final LedgerLineRepository       lineRepository;
    private final LedgerAccountRepository    accountRepository;
    private final LedgerPostingPolicy        postingPolicy;
    private final LedgerEntryFactory         entryFactory;
    private final LedgerService              ledgerService;
    private final FinancialIntegrityMetrics  integrityMetrics;

    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public LedgerEntry reverse(Long originalEntryId, String reason, Long postedByUserId) {
        MdcUtil.set(StructuredLogFields.LEDGER_ENTRY_ID, originalEntryId);
        try {
            return doReverse(originalEntryId, reason, postedByUserId);
        } finally {
            MdcUtil.remove(StructuredLogFields.LEDGER_ENTRY_ID);
        }
    }

    private LedgerEntry doReverse(Long originalEntryId, String reason, Long postedByUserId) {

        // 1. Acquire a pessimistic write lock on the original entry row.
        //    This serialises concurrent reversal requests: only one thread holds
        //    the lock at a time, eliminating the TOCTOU between the
        //    existsByReversalOfEntryId read and the reversal INSERT.
        LedgerEntry original = entryRepository.findByIdForUpdate(originalEntryId)
                .orElseThrow(() -> new MembershipException(
                        "Ledger entry not found: " + originalEntryId,
                        "LEDGER_ENTRY_NOT_FOUND",
                        HttpStatus.NOT_FOUND));

        // 2. Validate: reason, not already reversed, not reversing a reversal.
        //    existsByReversalOfEntryId is now safe — the FOR UPDATE above prevents
        //    any concurrent reversal from slipping past this check while we hold
        //    the lock.  The DB UNIQUE index on reversal_of_entry_id (V77) is the
        //    last-resort safety net if two requests entered concurrently before
        //    one acquired the lock.
        boolean alreadyReversed = entryRepository.existsByReversalOfEntryId(originalEntryId);
        if (alreadyReversed) {
            integrityMetrics.getReversalConflict().increment();
        }
        postingPolicy.validateReversal(original, reason, alreadyReversed);

        // 3. Load original lines
        List<LedgerLine> originalLines = lineRepository.findByEntryId(originalEntryId);
        if (originalLines.isEmpty()) {
            throw new MembershipException(
                    "Original ledger entry " + originalEntryId + " has no lines",
                    "LEDGER_ENTRY_HAS_NO_LINES",
                    HttpStatus.INTERNAL_SERVER_ERROR);
        }

        // 4. Build account id → name lookup (needed by LedgerService for account resolution)
        Map<Long, String> accountNameById = buildAccountNameMap(originalLines);

        // 5. Build mirrored (flipped) line requests
        List<LedgerLineRequest> flippedLines =
                entryFactory.buildReversalLines(originalLines, accountNameById);

        // 6. Persist via LedgerService — enforces balance + immutability guard.
        //    Wrap in a DataIntegrityViolationException catch: if two threads somehow
        //    both passed step 2 (e.g. from different pods with stale caches), the DB
        //    UNIQUE constraint on reversal_of_entry_id will reject the second INSERT
        //    with a unique_violation.  Translate that to a clean domain 409 rather
        //    than propagating a raw constraint exception to the caller.
        LedgerEntry reversal;
        try {
            reversal = ledgerService.postReversalEntry(
                    original, flippedLines, reason, postedByUserId);
        } catch (DataIntegrityViolationException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("uq_ledger_entries_reversal_of")) {
                integrityMetrics.getReversalConflict().increment();
                throw new MembershipException(
                        "Entry " + originalEntryId + " has already been reversed (concurrent request).",
                        "REVERSAL_ALREADY_EXISTS",
                        HttpStatus.CONFLICT);
            }
            throw ex;
        }

        log.info("Reversal posted: entry={} reverses entry={} reason=\"{}\" postedBy={}",
                reversal.getId(), originalEntryId, reason, postedByUserId);

        return reversal;
    }  // end doReverse

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Map<Long, String> buildAccountNameMap(List<LedgerLine> lines) {
        return lines.stream()
                .map(LedgerLine::getAccountId)
                .distinct()
                .collect(Collectors.toMap(
                        id -> id,
                        id -> accountRepository.findById(id)
                                .map(LedgerAccount::getName)
                                .orElseThrow(() -> new MembershipException(
                                        "Ledger account not found: id=" + id,
                                        "LEDGER_ACCOUNT_NOT_FOUND",
                                        HttpStatus.INTERNAL_SERVER_ERROR))));
    }
}
