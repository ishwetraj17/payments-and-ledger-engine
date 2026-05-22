package com.firstclub.platform.redis;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Redis-backed implementation that publishes invalidation events to the
 * {@code fc:cache:invalidate:<entityType>} channel and bumps the local
 * version counter via {@link CacheVersionManager}.
 */
@Service
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class RedisCacheInvalidationService implements CacheInvalidationService {

    static final String CHANNEL_PREFIX = "fc:cache:invalidate:";

    private final StringRedisTemplate redisTemplate;
    private final CacheVersionManager versionManager;

    @Override
    public void invalidate(String entityType, String entityId) {
        String channel = CHANNEL_PREFIX + entityType;
        try {
            redisTemplate.convertAndSend(channel, entityId);
            versionManager.bump(entityType, entityId);
            log.debug("[CACHE-INV] Published entityType={} id={}", entityType, entityId);
        } catch (Exception e) {
            log.warn("[CACHE-INV] Failed entityType={} id={}: {}", entityType, entityId, e.getMessage());
        }
    }
}
