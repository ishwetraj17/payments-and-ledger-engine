package com.firstclub.platform.lock;

import com.firstclub.membership.PostgresIntegrationTestBase;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;

/**
 * Proves Redis distributed lock correctness properties that unit tests with mocks cannot verify:
 *
 * <ul>
 *   <li>A stale owner token cannot release a lock held by a different owner.</li>
 *   <li>Fencing tokens are strictly monotonically increasing over sequential acquisitions.</li>
 *   <li>Fencing tokens from concurrent acquisitions of the same resource are all distinct.</li>
 *   <li>Extending an expired lock that was re-acquired by another owner returns false.</li>
 * </ul>
 *
 * <p>Requires a live Redis instance (started via Testcontainers) and a live PostgreSQL
 * instance (inherited from {@link PostgresIntegrationTestBase}).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Distributed Lock Concurrency — stale-owner safety, monotonic fencing tokens")
class DistributedLockConcurrencyIT extends PostgresIntegrationTestBase {

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379)
                    .withStartupTimeout(Duration.ofSeconds(60));

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("app.redis.enabled", () -> "true");
        registry.add("app.redis.host",    REDIS::getHost);
        registry.add("app.redis.port",    () -> REDIS.getMappedPort(6379));
    }

    @Autowired private DistributedLockService lockService;

    // ── Tests ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Stale owner token cannot release another holder's active lock")
    void staleOwnerToken_cannotReleaseActiveLock() {
        String resourceId = "stale-owner-" + UUID.randomUUID();

        LockHandle handleA = lockService.acquireWithRetry(
                "payment-intent", resourceId, Duration.ofSeconds(10), Duration.ofSeconds(5));
        assertThat(handleA.isReleased()).isFalse();

        boolean staleRelease = lockService.releaseByKeyAndOwner(
                handleA.getLockKey(), "stale-pod:0:00000000-0000-0000-0000-000000000000");

        assertThat(staleRelease)
                .as("release with wrong owner token must return false — Lua owner check prevents deletion")
                .isFalse();
        assertThat(handleA.isReleased())
                .as("original lock handle must remain un-released after stale attempt")
                .isFalse();

        handleA.close();
        assertThat(handleA.isReleased()).isTrue();
    }

    @Test
    @DisplayName("Fencing tokens are strictly monotonically increasing over 10 sequential acquisitions")
    void fencingTokens_strictlyMonotonic_sequentialAcquisitions() {
        String resourceId = "fence-seq-" + UUID.randomUUID();
        Duration ttl      = Duration.ofSeconds(10);
        Duration timeout  = Duration.ofSeconds(10);

        long previousToken = 0L;
        for (int i = 0; i < 10; i++) {
            try (LockHandle h = lockService.acquireWithRetry(
                    "subscription", resourceId, ttl, timeout)) {
                long token = h.getFenceToken();
                assertThat(token)
                        .as("fencing token at iteration %d must exceed previous token %d", i, previousToken)
                        .isGreaterThan(previousToken);
                previousToken = token;
            }
        }
    }

    @Test
    @DisplayName("Fencing tokens from 10 concurrent acquisitions are all distinct and positive")
    void fencingTokens_concurrentAcquisitions_allDistinctAndPositive() throws Exception {
        String resourceId = "fence-concurrent-" + UUID.randomUUID();
        int numThreads    = 10;
        CopyOnWriteArrayList<Long> tokens = new CopyOnWriteArrayList<>();
        ExecutorService pool              = Executors.newFixedThreadPool(numThreads);
        CyclicBarrier   barrier           = new CyclicBarrier(numThreads);
        List<Future<?>> futures           = new ArrayList<>();

        for (int i = 0; i < numThreads; i++) {
            futures.add(pool.submit(() -> {
                barrier.await();
                try (LockHandle h = lockService.acquireWithRetry(
                        "subscription", resourceId, Duration.ofSeconds(5), Duration.ofSeconds(60))) {
                    tokens.add(h.getFenceToken());
                }
                return null;
            }));
        }

        pool.shutdown();
        assertThat(pool.awaitTermination(90, TimeUnit.SECONDS))
                .as("all threads must complete within 90 s").isTrue();
        for (Future<?> f : futures) f.get();

        assertThat(tokens).as("all %d threads must record a fencing token", numThreads)
                .hasSize(numThreads);
        assertThat(new HashSet<>(tokens))
                .as("all fencing tokens must be distinct — each acquisition yields a unique INCR value")
                .hasSize(numThreads);
        tokens.forEach(t -> assertThat(t).as("every fencing token must be positive").isPositive());
    }

    @Test
    @DisplayName("Extend fails when lock TTL has expired and lock re-acquired by a different owner")
    void extend_failsWhenLockExpiredAndReacquiredByAnotherOwner() throws InterruptedException {
        String resourceId     = "extend-test-" + UUID.randomUUID();
        Duration shortTtl     = Duration.ofMillis(300);  // expires almost immediately
        Duration normalTtl    = Duration.ofSeconds(10);
        Duration waitTimeout  = Duration.ofSeconds(10);

        LockHandle handleA = lockService.acquireWithRetry(
                "subscription", resourceId, shortTtl, waitTimeout);
        assertThat(handleA.isReleased()).isFalse();

        Thread.sleep(500); // Let handleA's TTL expire in Redis

        LockHandle handleB = lockService.acquireWithRetry(
                "subscription", resourceId, normalTtl, waitTimeout);
        assertThat(handleB.isReleased()).isFalse();

        boolean extendedByA = lockService.extend(handleA, Duration.ofSeconds(30));
        assertThat(extendedByA)
                .as("expired lock holder (A) must not extend a lock now owned by B — "
                  + "Lua EXTEND checks owner before PEXPIRE")
                .isFalse();

        handleB.close();
    }
}
