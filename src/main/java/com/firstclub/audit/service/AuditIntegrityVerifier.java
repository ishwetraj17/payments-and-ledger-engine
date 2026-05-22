package com.firstclub.audit.service;

import com.firstclub.audit.entity.AuditEntry;
import com.firstclub.audit.repository.AuditEntryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Verifies the integrity of the audit hash chain for a merchant.
 *
 * <p>Walks entries in ascending chronological order and checks that each
 * entry's {@code previousHash} matches the prior entry's {@code entryHash},
 * and that each entry's {@code entryHash} is correctly computed from content.
 *
 * <p>Pre-V90 entries with null {@code entryHash} are skipped.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AuditIntegrityVerifier {

    private static final int MAX_VERIFY_BATCH = 1_000;

    private final AuditEntryRepository auditEntryRepository;
    private final AuditChainService    chainService;

    /**
     * Verifies up to {@value MAX_VERIFY_BATCH} entries in the merchant's chain.
     *
     * @return a result describing whether the chain is intact
     */
    @Transactional(readOnly = true)
    public VerificationResult verify(Long merchantId) {
        List<AuditEntry> entries = auditEntryRepository.findChainableEntriesByMerchantId(
                merchantId, PageRequest.of(0, MAX_VERIFY_BATCH));

        if (entries.isEmpty()) {
            return VerificationResult.ok(merchantId, 0);
        }

        String expectedPrevious = AuditChainService.GENESIS;
        int checked = 0;

        for (AuditEntry entry : entries) {
            // Verify stored previousHash matches expected chain link
            if (!expectedPrevious.equals(entry.getPreviousHash())) {
                log.error("Audit chain broken at entry {} (merchant={}): " +
                          "expected previousHash={} but found={}",
                        entry.getId(), merchantId, expectedPrevious, entry.getPreviousHash());
                return VerificationResult.broken(merchantId, entry.getId(), checked,
                        "Previous-hash mismatch at entry " + entry.getId());
            }
            // Verify entry's own hash is correct
            if (!chainService.verifyEntry(entry)) {
                return VerificationResult.broken(merchantId, entry.getId(), checked,
                        "Entry-hash recomputation failed for entry " + entry.getId());
            }
            expectedPrevious = entry.getEntryHash();
            checked++;
        }

        return VerificationResult.ok(merchantId, checked);
    }

    public record VerificationResult(
            Long   merchantId,
            boolean intact,
            int    entriesChecked,
            Long   brokenAtEntryId,
            String failureDetail
    ) {
        static VerificationResult ok(Long merchantId, int checked) {
            return new VerificationResult(merchantId, true, checked, null, null);
        }

        static VerificationResult broken(Long merchantId, Long entryId, int checked, String detail) {
            return new VerificationResult(merchantId, false, checked, entryId, detail);
        }
    }
}
