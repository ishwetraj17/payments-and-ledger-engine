package com.firstclub.outbox.service;

import com.firstclub.outbox.entity.OutboxEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Computes and verifies SHA-256 payload checksums for outbox events.
 *
 * <p>The checksum is computed at publish time by {@link OutboxService#publish}
 * and stored in {@code payload_checksum}.  Before handler dispatch,
 * {@link OutboxService#processSingleEvent} calls {@link #verify} to detect
 * in-flight row corruption.
 *
 * <p>Events written before V88 have a null checksum and are silently passed
 * through to avoid blocking their processing.
 */
@Service
@Slf4j
public class OutboxIntegrityService {

    /**
     * Computes the SHA-256 hex digest of the given UTF-8 string.
     *
     * @param payload the JSON string to hash
     * @return lowercase hex-encoded 64-char digest
     */
    public String computeChecksum(String payload) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is always available in the JVM
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * Verifies the stored checksum against the current payload.
     *
     * @param event the event to verify
     * @return {@code true} if the checksum is absent (pre-V88) or matches;
     *         {@code false} if the stored checksum does not match the payload
     */
    public boolean verify(OutboxEvent event) {
        String stored = event.getPayloadChecksum();
        if (stored == null) {
            return true;
        }
        String actual = computeChecksum(event.getPayload());
        if (!stored.equals(actual)) {
            log.error("Outbox payload checksum mismatch for event {} (type={}): stored={}, actual={}",
                    event.getId(), event.getEventType(), stored, actual);
            return false;
        }
        return true;
    }
}
