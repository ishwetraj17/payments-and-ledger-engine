package com.firstclub.platform.observability;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link MdcContextTaskDecorator}.
 */
@DisplayName("MdcContextTaskDecorator — Unit Tests")
class MdcContextTaskDecoratorTest {

    private MdcContextTaskDecorator decorator;

    @BeforeEach
    void setUp() {
        decorator = new MdcContextTaskDecorator();
        MDC.clear();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Nested
    @DisplayName("MDC propagation across thread boundary")
    class Propagation {

        @Test
        @DisplayName("propagates MDC key to decorated runnable")
        void propagatesSingleKey() {
            MDC.put("correlationId", "corr-abc-123");

            AtomicReference<String> captured = new AtomicReference<>();
            Runnable decorated = decorator.decorate(() -> captured.set(MDC.get("correlationId")));

            MDC.clear(); // simulate new thread: clear before running
            decorated.run();

            assertThat(captured.get()).isEqualTo("corr-abc-123");
        }

        @Test
        @DisplayName("propagates multiple MDC keys")
        void propagatesMultipleKeys() {
            MDC.put("traceId", "0af7651916cd43dd");
            MDC.put("spanId", "b7ad6b7169203331");
            MDC.put("merchantId", "42");

            AtomicReference<String> capturedTrace = new AtomicReference<>();
            AtomicReference<String> capturedSpan  = new AtomicReference<>();
            AtomicReference<String> capturedMerch = new AtomicReference<>();

            Runnable decorated = decorator.decorate(() -> {
                capturedTrace.set(MDC.get("traceId"));
                capturedSpan.set(MDC.get("spanId"));
                capturedMerch.set(MDC.get("merchantId"));
            });

            MDC.clear();
            decorated.run();

            assertThat(capturedTrace.get()).isEqualTo("0af7651916cd43dd");
            assertThat(capturedSpan.get()).isEqualTo("b7ad6b7169203331");
            assertThat(capturedMerch.get()).isEqualTo("42");
        }

        @Test
        @DisplayName("snapshot is captured at decoration time, not execution time")
        void snapshotCapturedAtDecorationTime() {
            MDC.put("existingKey", "value1");

            // Decorate BEFORE lateKey is added — snapshot contains only existingKey
            AtomicReference<String> capturedLate     = new AtomicReference<>("sentinel");
            AtomicReference<String> capturedExisting = new AtomicReference<>("sentinel");
            Runnable decorated = decorator.decorate(() -> {
                capturedExisting.set(MDC.get("existingKey"));
                capturedLate.set(MDC.get("lateKey"));
            });

            MDC.put("lateKey", "value2"); // added AFTER snapshot was taken

            MDC.clear();
            decorated.run();

            // existingKey was in the snapshot → propagated
            assertThat(capturedExisting.get()).isEqualTo("value1");
            // lateKey was NOT in the snapshot → not propagated
            assertThat(capturedLate.get()).isNull();
        }
    }

    @Nested
    @DisplayName("MDC cleanup after task")
    class Cleanup {

        @Test
        @DisplayName("clears MDC after task completes normally")
        void clearsMdcAfterNormalCompletion() {
            MDC.put("key1", "val1");
            Runnable decorated = decorator.decorate(() -> {});

            MDC.clear();
            MDC.put("threadOwnKey", "should-survive-after");
            decorated.run();

            assertThat(MDC.get("key1")).isNull();
            assertThat(MDC.get("threadOwnKey")).isNull(); // MDC.clear() in finally
        }

        @Test
        @DisplayName("clears MDC even when task throws")
        void clearsMdcAfterTaskThrows() {
            MDC.put("propagatedKey", "value");
            Runnable decorated = decorator.decorate(() -> { throw new RuntimeException("task fail"); });

            MDC.clear();
            try {
                decorated.run();
            } catch (RuntimeException ignored) {}

            // MDC must be clean regardless of exception
            assertThat(MDC.get("propagatedKey")).isNull();
        }
    }

    @Nested
    @DisplayName("Empty MDC handling")
    class EmptyMdc {

        @Test
        @DisplayName("works correctly when MDC is empty at decoration time")
        void handlesEmptyMdc() {
            AtomicReference<Throwable> error = new AtomicReference<>();
            Runnable decorated = decorator.decorate(() -> {});
            try {
                decorated.run();
            } catch (Throwable t) {
                error.set(t);
            }
            assertThat(error.get()).isNull();
        }
    }
}
