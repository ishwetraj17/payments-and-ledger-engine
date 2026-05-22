package com.firstclub.platform.datasource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ForcePrimaryContext} thread-local lifecycle and
 * interaction with {@link PoolSegmentedDataSource} routing.
 */
@DisplayName("ForcePrimaryContext — thread-local lifecycle and routing override")
class ForcePrimaryContextTest {

    @AfterEach
    void cleanup() {
        ForcePrimaryContext.clear();
        ReadRouteContext.clear();
    }

    // ── Default state ──────────────────────────────────────────────────────

    @Test
    @DisplayName("isForcePrimary is false when not set")
    void defaultState_isFalse() {
        assertThat(ForcePrimaryContext.isForcePrimary()).isFalse();
    }

    // ── testForcePrimary_overridesReadOnly ─────────────────────────────────

    @Test
    @DisplayName("testForcePrimary_overridesReadOnly — datasource routes to workload key, not REPLICA")
    void testForcePrimary_overridesReadOnly() {
        PoolSegmentedDataSource ds = new PoolSegmentedDataSource();
        ds.setReplicaRegistered(true);

        try (var readCtx = ReadRouteContext.asReadOnly()) {
            assertThat(ds.determineCurrentLookupKey())
                    .as("Without ForcePrimary, read-only should route to REPLICA")
                    .isEqualTo(PoolSegmentedDataSource.REPLICA_KEY);

            try (var primaryCtx = ForcePrimaryContext.asPrimary()) {
                assertThat(ForcePrimaryContext.isForcePrimary()).isTrue();
                assertThat(ds.determineCurrentLookupKey())
                        .as("ForcePrimary must override ReadOnly routing")
                        .isEqualTo(WorkloadContext.current());
                assertThat(ds.determineCurrentLookupKey())
                        .isNotEqualTo(PoolSegmentedDataSource.REPLICA_KEY);
            }

            assertThat(ForcePrimaryContext.isForcePrimary())
                    .as("Flag must be cleared after try-with-resources")
                    .isFalse();
            assertThat(ds.determineCurrentLookupKey())
                    .as("After ForcePrimary closes, read-only routing should restore")
                    .isEqualTo(PoolSegmentedDataSource.REPLICA_KEY);
        }
    }

    // ── testNested_innerForcePrimary_overridesOuter ────────────────────────

    @Test
    @DisplayName("testNested_innerForcePrimary_overridesOuter — nested scopes restore correctly")
    void testNested_innerForcePrimary_overridesOuter() {
        assertThat(ForcePrimaryContext.isForcePrimary()).isFalse();

        try (var outer = ForcePrimaryContext.asPrimary()) {
            assertThat(ForcePrimaryContext.isForcePrimary()).isTrue();

            try (var inner = ForcePrimaryContext.asPrimary()) {
                assertThat(ForcePrimaryContext.isForcePrimary()).isTrue();
            }

            assertThat(ForcePrimaryContext.isForcePrimary())
                    .as("After inner close, outer scope still active — flag should be cleared (remove semantics)")
                    .isFalse();
        }

        assertThat(ForcePrimaryContext.isForcePrimary()).isFalse();
    }

    // ── testAutoClose_clearsContext ────────────────────────────────────────

    @Test
    @DisplayName("testAutoClose_clearsContext — flag is cleared even when exception is thrown")
    void testAutoClose_clearsContext() {
        try {
            try (var ctx = ForcePrimaryContext.asPrimary()) {
                assertThat(ForcePrimaryContext.isForcePrimary()).isTrue();
                throw new RuntimeException("simulated failure");
            }
        } catch (RuntimeException ignored) {}

        assertThat(ForcePrimaryContext.isForcePrimary()).isFalse();
    }

    @Test
    @DisplayName("clear() directly removes the flag")
    void clear_removesFlag() {
        try (var ctx = ForcePrimaryContext.asPrimary()) {
            assertThat(ForcePrimaryContext.isForcePrimary()).isTrue();
        }
        ForcePrimaryContext.clear();
        assertThat(ForcePrimaryContext.isForcePrimary()).isFalse();
    }

    // ── Routing key without replica ────────────────────────────────────────

    @Nested
    @DisplayName("PoolSegmentedDataSource routing with ForcePrimary")
    class RoutingKey {

        @Test
        @DisplayName("ForcePrimary with no read-only still routes to workload key")
        void forcePrimary_withoutReadOnly_routesToWorkload() {
            PoolSegmentedDataSource ds = new PoolSegmentedDataSource();
            ds.setReplicaRegistered(true);

            try (var ctx = ForcePrimaryContext.asPrimary()) {
                assertThat(ds.determineCurrentLookupKey())
                        .isEqualTo(WorkloadContext.current())
                        .isNotEqualTo(PoolSegmentedDataSource.REPLICA_KEY);
            }
        }

        @Test
        @DisplayName("ForcePrimary routes to correct workload type when WorkloadContext is set")
        void forcePrimary_respectsWorkloadContext() {
            PoolSegmentedDataSource ds = new PoolSegmentedDataSource();
            ds.setReplicaRegistered(true);

            try (var wc = WorkloadContext.with(WorkloadType.SCHEDULER)) {
                try (var fp = ForcePrimaryContext.asPrimary()) {
                    try (var ro = ReadRouteContext.asReadOnly()) {
                        assertThat(ds.determineCurrentLookupKey())
                                .isEqualTo(WorkloadType.SCHEDULER);
                    }
                }
            }
        }
    }
}
