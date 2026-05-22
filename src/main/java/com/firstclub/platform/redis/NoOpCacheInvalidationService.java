package com.firstclub.platform.redis;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * No-op fallback when Redis is disabled. Cache invalidation signals are
 * silently dropped, which is safe for single-node dev/test environments.
 */
@Service
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false", matchIfMissing = true)
public class NoOpCacheInvalidationService implements CacheInvalidationService {

    @Override
    public void invalidate(String entityType, String entityId) {
        // no-op in dev/test
    }
}
