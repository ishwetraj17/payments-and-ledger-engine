package com.firstclub.outbox.shard;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * Ketama-style consistent hash ring that minimizes key remapping when the shard count changes.
 *
 * <p>Each physical shard is represented by {@code virtualNodesPerShard} points on the ring,
 * reducing the variance in per-shard load.  Routing uses CRC32 of the key bytes to
 * find the nearest clock-wise virtual node, and wraps around to the first node if none
 * is found at or after the key's position.
 */
public final class ConsistentHashRing {

    private final TreeMap<Integer, Integer> ring;
    private final int physicalShards;

    /**
     * Builds a ring with the given number of physical shards and virtual nodes per shard.
     *
     * @param physicalShards      number of physical shards (must be &gt; 0)
     * @param virtualNodesPerShard virtual replicas per shard (150 is a typical production value)
     */
    public ConsistentHashRing(int physicalShards, int virtualNodesPerShard) {
        if (physicalShards <= 0) throw new IllegalArgumentException("physicalShards must be > 0");
        if (virtualNodesPerShard <= 0) throw new IllegalArgumentException("virtualNodesPerShard must be > 0");
        this.physicalShards = physicalShards;
        this.ring = new TreeMap<>();
        for (int i = 0; i < physicalShards; i++) {
            for (int j = 0; j < virtualNodesPerShard; j++) {
                ring.put(hash32(i + ":" + j), i);
            }
        }
    }

    /**
     * Returns the shard index [0, physicalShards) for the given key.
     * Null or blank keys are mapped to shard 0.
     */
    public int shardFor(String key) {
        if (key == null || key.isBlank()) return 0;
        int h = hash32(key);
        Map.Entry<Integer, Integer> entry = ring.ceilingEntry(h);
        if (entry == null) {
            entry = ring.firstEntry();
        }
        return entry.getValue();
    }

    /**
     * Returns the total number of virtual-node entries in the ring (physicalShards × virtualNodesPerShard,
     * minus any CRC32 collisions).
     */
    public int size() {
        return ring.size();
    }

    /**
     * Compares routing for {@code key} under this ring and {@code other}; returns {@code true} when
     * both rings map the key to the same physical shard.
     */
    public boolean equals(ConsistentHashRing other, String key) {
        return this.shardFor(key) == other.shardFor(key);
    }

    private static int hash32(String value) {
        CRC32 crc = new CRC32();
        crc.update(value.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    public int getPhysicalShards() {
        return physicalShards;
    }
}
