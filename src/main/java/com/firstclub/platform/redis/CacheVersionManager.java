package com.firstclub.platform.redis;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Manages monotonically increasing version counters in Redis for cache-key
 * versioning.
 *
 * <h3>Pattern</h3>
 * Cache keys include the current version: {@code fc:cache:merchant:42:v7}.
 * When an entity is mutated, {@link #bump} increments the Redis counter.
 * On the next read, the caller fetches the version, constructs the new key,
 * and misses — triggering a DB reload.  Old versioned keys expire via TTL.
 *
 * <h3>Thread-safety</h3>
 * Redis INCR is atomic; there is no race between bump and read-version calls.
 */
@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class CacheVersionManager {

    static final String VERSION_KEY_PREFIX = "fc:cv:";
    static final Duration VERSION_TTL = Duration.ofHours(24);

    private final StringRedisTemplate redisTemplate;
    private final MeterRegistry       meterRegistry;

    private Counter bumpTotal;
    private Counter bumpFailed;
    private Counter readFailed;

    @PostConstruct
    void registerMetrics() {
        bumpTotal = Counter.builder("cache.version.bump.total")
                .description("Total cache version bumps issued")
                .register(meterRegistry);
        bumpFailed = Counter.builder("cache.version.bump.failed.total")
                .description("Cache version bump operations that failed (Redis unavailable)")
                .register(meterRegistry);
        readFailed = Counter.builder("cache.version.read.failed.total")
                .description("Cache version read operations that failed (Redis unavailable)")
                .register(meterRegistry);
    }

    /**
     * Increments the version counter for the given entity and returns the
     * new version number.
     *
     * @param entityType logical entity class name
     * @param entityId   primary key as string
     * @return new version number after the bump
     */
    public long bump(String entityType, String entityId) {
        String key = versionKey(entityType, entityId);
        try {
            Long version = redisTemplate.opsForValue().increment(key);
            redisTemplate.expire(key, VERSION_TTL);
            log.debug("[CACHE-VER] Bumped {}:{} → v{}", entityType, entityId, version);
            bumpTotal.increment();
            return version != null ? version : 1L;
        } catch (Exception e) {
            log.warn("[CACHE-VER] Bump failed for {}:{}: {}", entityType, entityId, e.getMessage());
            bumpFailed.increment();
            return 0L;
        }
    }

    /**
     * Returns the current version for the given entity, or 0 if none exists.
     *
     * @param entityType logical entity class name
     * @param entityId   primary key as string
     * @return current version (0 = not yet tracked)
     */
    public long currentVersion(String entityType, String entityId) {
        String key = versionKey(entityType, entityId);
        try {
            String val = redisTemplate.opsForValue().get(key);
            return val != null ? Long.parseLong(val) : 0L;
        } catch (Exception e) {
            log.warn("[CACHE-VER] Read failed for {}:{}: {}", entityType, entityId, e.getMessage());
            readFailed.increment();
            return 0L;
        }
    }

    /**
     * Builds the canonical versioned cache key.
     *
     * @param entityType logical entity class name
     * @param entityId   primary key as string
     * @param version    version number from {@link #currentVersion}
     * @return versioned cache key string, e.g. {@code fc:cache:merchant:42:v7}
     */
    public String versionedCacheKey(String entityType, String entityId, long version) {
        return "fc:cache:" + entityType + ":" + entityId + ":v" + version;
    }

    private String versionKey(String entityType, String entityId) {
        return VERSION_KEY_PREFIX + entityType + ":" + entityId;
    }
}
