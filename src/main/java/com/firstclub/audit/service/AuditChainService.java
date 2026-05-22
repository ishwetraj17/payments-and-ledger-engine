package com.firstclub.audit.service;

import com.firstclub.audit.entity.AuditEntry;
import com.firstclub.audit.repository.AuditEntryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Computes and verifies the hash chain over audit entries.
 *
 * <h3>Chain construction</h3>
 * Each entry's {@code entryHash} is the SHA-256 digest of:
 * <pre>
 *   previousHash | operationType | action | entityType | entityId | merchantId
 * </pre>
 * where {@code previousHash} is {@code "GENESIS"} for the first entry per merchant.
 *
 * <h3>Backward compatibility</h3>
 * Pre-V90 entries have null {@code entryHash}.  The integrity verifier skips such
 * entries rather than reporting spurious failures.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AuditChainService {

    public static final String GENESIS = "GENESIS";

    private final AuditEntryRepository auditEntryRepository;

    /**
     * Computes previousHash and entryHash for a new audit entry.
     *
     * @param merchantId the merchant the entry belongs to (may be null for system entries)
     * @return a two-element array: [{@code previousHash}, {@code entryHash}]
     */
    public String[] computeHashes(Long merchantId, String operationType, String action,
                                  String entityType, Long entityId) {
        String previousHash = latestHash(merchantId);
        String entryHash = hash(previousHash, operationType, action, entityType, entityId, merchantId);
        return new String[]{previousHash, entryHash};
    }

    /**
     * Verifies an entry's hash is consistent with its stored previousHash and content.
     *
     * @return true if valid (or if entryHash is null for pre-V90 compatibility)
     */
    public boolean verifyEntry(AuditEntry entry) {
        if (entry.getEntryHash() == null) {
            return true;
        }
        String expected = hash(
                entry.getPreviousHash(),
                entry.getOperationType(),
                entry.getAction(),
                entry.getEntityType(),
                entry.getEntityId(),
                entry.getMerchantId());
        if (!expected.equals(entry.getEntryHash())) {
            log.error("Audit chain integrity failure for entry {} (merchant={}): expected={} stored={}",
                    entry.getId(), entry.getMerchantId(), expected, entry.getEntryHash());
            return false;
        }
        return true;
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    private String latestHash(Long merchantId) {
        java.util.List<String> hashes = auditEntryRepository.findLatestEntryHashByMerchantId(
                merchantId, PageRequest.of(0, 1));
        return hashes.isEmpty() ? GENESIS : hashes.get(0);
    }

    public String hash(String previousHash, String operationType, String action,
                String entityType, Long entityId, Long merchantId) {
        String input = String.join("|",
                safeStr(previousHash),
                safeStr(operationType),
                safeStr(action),
                safeStr(entityType),
                safeStr(entityId),
                safeStr(merchantId));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String safeStr(Object o) {
        return o == null ? "" : o.toString();
    }
}
