package com.firstclub.audit;

import com.firstclub.audit.entity.AuditEntry;
import com.firstclub.audit.repository.AuditEntryRepository;
import com.firstclub.audit.service.AuditChainService;
import com.firstclub.audit.service.AuditIntegrityVerifier;
import com.firstclub.audit.service.AuditIntegrityVerifier.VerificationResult;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("Audit Hash Chain Tests")
class AuditHashChainTest {

    @Mock private AuditEntryRepository repository;

    private AuditChainService     chainService;
    private AuditIntegrityVerifier verifier;

    @BeforeEach
    void setUp() {
        chainService = new AuditChainService(repository);
        verifier     = new AuditIntegrityVerifier(repository, chainService);
    }

    // ─── AuditChainService.computeHashes ─────────────────────────────────────

    @Nested
    @DisplayName("computeHashes()")
    class ComputeHashes {

        @Test
        @DisplayName("first entry uses GENESIS as previousHash")
        void firstEntryUsesGenesis() {
            when(repository.findLatestEntryHashByMerchantId(eq(1L), any(Pageable.class)))
                    .thenReturn(List.of());

            String[] hashes = chainService.computeHashes(1L, "OP", "action", "Entity", 10L);

            assertThat(hashes[0]).isEqualTo(AuditChainService.GENESIS);
        }

        @Test
        @DisplayName("subsequent entry uses prior entryHash as previousHash")
        void subsequentEntryUsesPriorHash() {
            when(repository.findLatestEntryHashByMerchantId(eq(1L), any(Pageable.class)))
                    .thenReturn(List.of("priorhashvalue123"));

            String[] hashes = chainService.computeHashes(1L, "OP", "action", "Entity", 10L);

            assertThat(hashes[0]).isEqualTo("priorhashvalue123");
        }

        @Test
        @DisplayName("entryHash is a 64-char hex string")
        void entryHashIsHex64() {
            when(repository.findLatestEntryHashByMerchantId(any(), any(Pageable.class)))
                    .thenReturn(List.of());

            String[] hashes = chainService.computeHashes(1L, "OP", "action", "Entity", 10L);

            assertThat(hashes[1]).hasSize(64).matches("[0-9a-f]+");
        }

        @Test
        @DisplayName("same inputs produce same hash (deterministic)")
        void deterministic() {
            when(repository.findLatestEntryHashByMerchantId(any(), any(Pageable.class)))
                    .thenReturn(List.of());

            String[] h1 = chainService.computeHashes(1L, "OP", "action", "Entity", 10L);
            String[] h2 = chainService.computeHashes(1L, "OP", "action", "Entity", 10L);

            assertThat(h1[1]).isEqualTo(h2[1]);
        }

        @Test
        @DisplayName("different merchant produces different hash")
        void differentMerchantDifferentHash() {
            when(repository.findLatestEntryHashByMerchantId(any(), any(Pageable.class)))
                    .thenReturn(List.of());

            String[] h1 = chainService.computeHashes(1L, "OP", "action", "Entity", 10L);
            String[] h2 = chainService.computeHashes(2L, "OP", "action", "Entity", 10L);

            assertThat(h1[1]).isNotEqualTo(h2[1]);
        }
    }

    // ─── AuditChainService.verifyEntry ───────────────────────────────────────

    @Nested
    @DisplayName("verifyEntry()")
    class VerifyEntry {

        @Test
        @DisplayName("returns true when entry hash is correct")
        void correctHash() {
            // hash must match the fields that buildEntry(1L, ...) sets: op="OP", action="a1", et="E", id=1, merchant=1
            String expected = chainService.hash("GENESIS", "OP", "a1", "E", 1L, 1L);
            AuditEntry entry = buildEntry(1L, "GENESIS", expected);

            assertThat(chainService.verifyEntry(entry)).isTrue();
        }

        @Test
        @DisplayName("returns false when entry hash is tampered")
        void tamperedHash() {
            AuditEntry entry = buildEntry(1L, "GENESIS", "0".repeat(64));

            assertThat(chainService.verifyEntry(entry)).isFalse();
        }

        @Test
        @DisplayName("returns true when entryHash is null (pre-V90 row)")
        void nullHashPassesThrough() {
            AuditEntry entry = buildEntry(1L, "GENESIS", null);

            assertThat(chainService.verifyEntry(entry)).isTrue();
        }
    }

    // ─── AuditIntegrityVerifier ───────────────────────────────────────────────

    @Nested
    @DisplayName("AuditIntegrityVerifier.verify()")
    class VerifyChain {

        @Test
        @DisplayName("returns ok with 0 checked when no chained entries exist")
        void emptyChain() {
            when(repository.findChainableEntriesByMerchantId(eq(1L), any(Pageable.class)))
                    .thenReturn(List.of());

            VerificationResult result = verifier.verify(1L);

            assertThat(result.intact()).isTrue();
            assertThat(result.entriesChecked()).isZero();
        }

        @Test
        @DisplayName("verifies a valid two-entry chain")
        void validTwoEntryChain() {
            String hash1 = chainService.hash("GENESIS", "OP", "a1", "E", 1L, 1L);
            String hash2 = chainService.hash(hash1, "OP", "a2", "E", 2L, 1L);

            AuditEntry e1 = buildEntry(1L, "GENESIS", hash1);
            AuditEntry e2 = buildEntry(2L, hash1, hash2);

            when(repository.findChainableEntriesByMerchantId(eq(1L), any(Pageable.class)))
                    .thenReturn(List.of(e1, e2));

            VerificationResult result = verifier.verify(1L);

            assertThat(result.intact()).isTrue();
            assertThat(result.entriesChecked()).isEqualTo(2);
        }

        @Test
        @DisplayName("detects broken chain when previousHash does not match prior entryHash")
        void brokenChainPreviousHash() {
            String hash1 = chainService.hash("GENESIS", "OP", "a1", "E", 1L, 1L);
            // e2 points to wrong previousHash
            String hash2 = chainService.hash("wrongprev", "OP", "a2", "E", 2L, 1L);

            AuditEntry e1 = buildEntry(1L, "GENESIS", hash1);
            AuditEntry e2 = buildEntry(2L, "wrongprev", hash2);

            when(repository.findChainableEntriesByMerchantId(eq(1L), any(Pageable.class)))
                    .thenReturn(List.of(e1, e2));

            VerificationResult result = verifier.verify(1L);

            assertThat(result.intact()).isFalse();
            assertThat(result.brokenAtEntryId()).isEqualTo(2L);
        }

        @Test
        @DisplayName("detects tampered entry hash")
        void tamperedEntryHash() {
            // Store a wrong hash value for e1
            AuditEntry e1 = buildEntry(1L, "GENESIS", "0".repeat(64));

            when(repository.findChainableEntriesByMerchantId(eq(1L), any(Pageable.class)))
                    .thenReturn(List.of(e1));

            VerificationResult result = verifier.verify(1L);

            assertThat(result.intact()).isFalse();
            assertThat(result.brokenAtEntryId()).isEqualTo(1L);
        }
    }

    // ─── helpers ─────────────────────────────────────────────────────────────

    private AuditEntry buildEntry(Long id, String previousHash, String entryHash) {
        return AuditEntry.builder()
                .id(id)
                .merchantId(1L)
                .operationType("OP")
                .action("a" + id)
                .entityType("E")
                .entityId(id)
                .success(true)
                .previousHash(previousHash)
                .entryHash(entryHash)
                .build();
    }
}
