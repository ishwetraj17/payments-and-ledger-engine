package com.firstclub.platform.datasource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkloadContextTest {

    @AfterEach
    void cleanup() {
        WorkloadContext.clear();
    }

    @Nested
    class DefaultBehavior {

        @Test
        void default_isApi() {
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.API);
        }

        @Test
        void afterClear_returnsApi() {
            WorkloadContext.set(WorkloadType.SCHEDULER);
            WorkloadContext.clear();
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.API);
        }
    }

    @Nested
    class SetAndGet {

        @Test
        void set_changesContext() {
            WorkloadContext.set(WorkloadType.SCHEDULER);
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.SCHEDULER);
        }

        @Test
        void set_outbox() {
            WorkloadContext.set(WorkloadType.OUTBOX);
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.OUTBOX);
        }

        @Test
        void set_reconciliation() {
            WorkloadContext.set(WorkloadType.RECONCILIATION);
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.RECONCILIATION);
        }
    }

    @Nested
    class BoundContext {

        @Test
        void with_setsContextForDuration() {
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.API);
            try (var ignored = WorkloadContext.with(WorkloadType.SCHEDULER)) {
                assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.SCHEDULER);
            }
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.API);
        }

        @Test
        void with_restoresPreviousContext_notJustDefault() {
            WorkloadContext.set(WorkloadType.OUTBOX);
            try (var ignored = WorkloadContext.with(WorkloadType.RECONCILIATION)) {
                assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.RECONCILIATION);
            }
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.OUTBOX);
        }

        @Test
        void with_nested_restoresEachLayer() {
            try (var outer = WorkloadContext.with(WorkloadType.SCHEDULER)) {
                assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.SCHEDULER);
                try (var inner = WorkloadContext.with(WorkloadType.OUTBOX)) {
                    assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.OUTBOX);
                }
                assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.SCHEDULER);
            }
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.API);
        }

        @Test
        void with_restoresOnException() {
            assertThatThrownBy(() -> {
                try (var ignored = WorkloadContext.with(WorkloadType.RECONCILIATION)) {
                    assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.RECONCILIATION);
                    throw new RuntimeException("simulated error");
                }
            }).isInstanceOf(RuntimeException.class);
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.API);
        }
    }

    @Nested
    class ThreadIsolation {

        @Test
        void context_isThreadLocal() throws InterruptedException {
            WorkloadContext.set(WorkloadType.SCHEDULER);

            AtomicReference<WorkloadType> otherThreadContext = new AtomicReference<>();
            Thread other = new Thread(() -> otherThreadContext.set(WorkloadContext.current()));
            other.start();
            other.join();

            assertThat(otherThreadContext.get()).isEqualTo(WorkloadType.API);
            assertThat(WorkloadContext.current()).isEqualTo(WorkloadType.SCHEDULER);
        }
    }
}
