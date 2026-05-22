package com.firstclub.platform.datasource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ReadRouteContext} thread-local semantics.
 * The aspect logic is thin (sets context, proceeds, clears) — these tests
 * validate the context lifecycle directly.
 */
@DisplayName("ReadRouteContext — thread-local lifecycle")
class ReadRouteAspectTest {

    @AfterEach
    void cleanup() {
        ReadRouteContext.clear();
    }

    @Nested
    @DisplayName("isReadOnly default")
    class DefaultState {

        @Test
        @DisplayName("falseWhenNotSet")
        void defaultIsNotReadOnly() {
            assertThat(ReadRouteContext.isReadOnly()).isFalse();
        }
    }

    @Nested
    @DisplayName("asReadOnly try-with-resources")
    class TryWithResources {

        @Test
        @DisplayName("readOnlySetWhileInsideBlock")
        void readOnlySetInsideBlock() {
            try (var ctx = ReadRouteContext.asReadOnly()) {
                assertThat(ReadRouteContext.isReadOnly()).isTrue();
            }
        }

        @Test
        @DisplayName("clearedAfterBlock")
        void clearedAfterBlock() {
            try (var ctx = ReadRouteContext.asReadOnly()) {
                assertThat(ReadRouteContext.isReadOnly()).isTrue();
            }
            assertThat(ReadRouteContext.isReadOnly()).isFalse();
        }

        @Test
        @DisplayName("clearedEvenWhenExceptionThrown")
        void clearedOnException() {
            try {
                try (var ctx = ReadRouteContext.asReadOnly()) {
                    throw new RuntimeException("simulated");
                }
            } catch (RuntimeException ignored) {}
            assertThat(ReadRouteContext.isReadOnly()).isFalse();
        }

        @Test
        @DisplayName("nestedBlocksRestoreCorrectly")
        void nestedBlocks() {
            assertThat(ReadRouteContext.isReadOnly()).isFalse();
            try (var outer = ReadRouteContext.asReadOnly()) {
                assertThat(ReadRouteContext.isReadOnly()).isTrue();
            }
            assertThat(ReadRouteContext.isReadOnly()).isFalse();
        }
    }

    @Nested
    @DisplayName("PoolSegmentedDataSource routing key")
    class RoutingKey {

        @Test
        @DisplayName("returnsReplicaKeyWhenReadOnlyAndRegistered")
        void returnsReplicaKeyWhenReadOnly() {
            PoolSegmentedDataSource ds = new PoolSegmentedDataSource();
            ds.setReplicaRegistered(true);

            try (var ctx = ReadRouteContext.asReadOnly()) {
                assertThat(ds.determineCurrentLookupKey())
                        .isEqualTo(PoolSegmentedDataSource.REPLICA_KEY);
            }
        }

        @Test
        @DisplayName("returnsWorkloadKeyWhenReadOnlyButNoReplicaRegistered")
        void fallsBackToWorkloadWhenNoReplica() {
            PoolSegmentedDataSource ds = new PoolSegmentedDataSource();
            ds.setReplicaRegistered(false);

            try (var ctx = ReadRouteContext.asReadOnly()) {
                assertThat(ds.determineCurrentLookupKey())
                        .isEqualTo(WorkloadType.API);
            }
        }

        @Test
        @DisplayName("returnsWorkloadKeyWhenNotReadOnly")
        void usesWorkloadWhenNotReadOnly() {
            PoolSegmentedDataSource ds = new PoolSegmentedDataSource();
            ds.setReplicaRegistered(true);

            try (var ctx = WorkloadContext.with(WorkloadType.SCHEDULER)) {
                assertThat(ds.determineCurrentLookupKey())
                        .isEqualTo(WorkloadType.SCHEDULER);
            }
        }
    }
}
