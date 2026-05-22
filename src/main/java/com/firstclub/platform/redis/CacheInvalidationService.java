package com.firstclub.platform.redis;

/**
 * Publishes cache-invalidation signals so all nodes evict stale entries.
 *
 * <p>Two implementations:
 * <ul>
 *   <li>{@link RedisCacheInvalidationService} — active when {@code app.redis.enabled=true};
 *       publishes via Redis pub/sub and bumps the local version counter.</li>
 *   <li>{@link NoOpCacheInvalidationService} — active by default; safe for single-node dev/test.</li>
 * </ul>
 */
public interface CacheInvalidationService {

    /**
     * Signals all pods to evict any cached representation of the given entity.
     *
     * @param entityType logical entity class name, e.g. "MerchantAccount"
     * @param entityId   string representation of the primary key
     */
    void invalidate(String entityType, String entityId);
}
