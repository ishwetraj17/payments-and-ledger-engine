package com.firstclub.outbox.shard;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ConsistentHashRing Unit Tests")
class ConsistentHashRingTest {

    private static final int SHARDS          = 4;
    private static final int VIRTUAL_NODES   = 150;

    // ── Stable assignment ──────────────────────────────────────────────────

    @Test
    @DisplayName("testShardAssignment_isStableWhenRingUnchanged — same key always maps to same shard")
    void testShardAssignment_isStableWhenRingUnchanged() {
        ConsistentHashRing ring = new ConsistentHashRing(SHARDS, VIRTUAL_NODES);

        for (int i = 0; i < 100; i++) {
            String key = "AGGREGATE_TYPE_" + i;
            int first  = ring.shardFor(key);
            int second = ring.shardFor(key);
            assertThat(first).isEqualTo(second)
                    .isGreaterThanOrEqualTo(0)
                    .isLessThan(SHARDS);
        }
    }

    // ── Minimal rehash on expansion ────────────────────────────────────────

    @Test
    @DisplayName("testAddingShards_minimizesRehash — adding 4→8 shards moves fewer keys than modulo rehash would (~75%)")
    void testAddingShards_minimizesRehash() {
        ConsistentHashRing ring4 = new ConsistentHashRing(4, VIRTUAL_NODES);
        ConsistentHashRing ring8 = new ConsistentHashRing(8, VIRTUAL_NODES);

        int totalKeys = 1000;
        int moved = 0;
        for (int i = 0; i < totalKeys; i++) {
            String key = "key-" + i;
            if (ring4.shardFor(key) != ring8.shardFor(key)) {
                moved++;
            }
        }

        double movedFraction = (double) moved / totalKeys;
        // Consistent hashing: doubling shards moves ~50% of keys on average.
        // Modulo hashing would move ~75% (all keys on odd shards remap).
        // We require <65% to confirm consistent hashing provides a benefit.
        assertThat(movedFraction)
                .as("Expected consistent hashing to move fewer keys than modulo rehash, but %.1f%% moved",
                        movedFraction * 100)
                .isLessThan(0.65);
    }

    // ── Null and blank ─────────────────────────────────────────────────────

    @Test
    @DisplayName("testNullAndBlankKey_returnsShard0")
    void testNullAndBlankKey_returnsShard0() {
        ConsistentHashRing ring = new ConsistentHashRing(SHARDS, VIRTUAL_NODES);

        assertThat(ring.shardFor(null)).isEqualTo(0);
        assertThat(ring.shardFor("")).isEqualTo(0);
        assertThat(ring.shardFor("   ")).isEqualTo(0);
    }

    // ── Distribution ──────────────────────────────────────────────────────

    @Test
    @DisplayName("testDistribution_isReasonablyUniform — 1000 keys, every shard gets >5%")
    void testDistribution_isReasonablyUniform() {
        ConsistentHashRing ring = new ConsistentHashRing(SHARDS, VIRTUAL_NODES);

        Map<Integer, Integer> counts = new HashMap<>();
        int totalKeys = 1000;
        for (int i = 0; i < totalKeys; i++) {
            int shard = ring.shardFor(UUID.randomUUID().toString());
            counts.merge(shard, 1, Integer::sum);
        }

        assertThat(counts).hasSize(SHARDS);
        counts.forEach((shard, count) -> {
            double fraction = (double) count / totalKeys;
            assertThat(fraction)
                    .as("Shard %d received only %.1f%% of keys — distribution is too uneven", shard, fraction * 100)
                    .isGreaterThan(0.05);
        });
    }

    // ── Ring size ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("ring.size() is at most physicalShards * virtualNodesPerShard (CRC32 collisions reduce it)")
    void ringSize_isAtMostExpectedMaximum() {
        ConsistentHashRing ring = new ConsistentHashRing(SHARDS, VIRTUAL_NODES);
        assertThat(ring.size())
                .isGreaterThan(0)
                .isLessThanOrEqualTo(SHARDS * VIRTUAL_NODES);
    }

    // ── equals(ring, key) ──────────────────────────────────────────────────

    @Test
    @DisplayName("equals(other, key) returns true when both rings route the key identically")
    void equalsMethod_sameRingConfig_allKeysMatch() {
        ConsistentHashRing ring1 = new ConsistentHashRing(SHARDS, VIRTUAL_NODES);
        ConsistentHashRing ring2 = new ConsistentHashRing(SHARDS, VIRTUAL_NODES);

        for (int i = 0; i < 50; i++) {
            String key = "key-" + i;
            assertThat(ring1.equals(ring2, key)).isTrue();
        }
    }

    @Test
    @DisplayName("equals(other, key) returns false for keys that move when shard count changes")
    void equalsMethod_differentShardCount_someKeysDiffer() {
        ConsistentHashRing ring4 = new ConsistentHashRing(4,  VIRTUAL_NODES);
        ConsistentHashRing ring8 = new ConsistentHashRing(8,  VIRTUAL_NODES);

        boolean anyDiffer = false;
        for (int i = 0; i < 100; i++) {
            if (!ring4.equals(ring8, "key-" + i)) {
                anyDiffer = true;
                break;
            }
        }
        assertThat(anyDiffer).isTrue();
    }
}
