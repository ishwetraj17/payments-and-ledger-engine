package com.firstclub.platform.datasource;

/**
 * Thread-local holder for the current database workload type.
 *
 * <h3>Usage pattern (try-with-resources)</h3>
 * <pre>
 *   try (var ctx = WorkloadContext.with(WorkloadType.SCHEDULER)) {
 *       schedulerService.runBatch();
 *   }
 *   // context automatically restored to previous value on close
 * </pre>
 *
 * <h3>Interaction with Spring @Transactional</h3>
 * Spring's JPA transaction manager resolves the DataSource connection once at the
 * start of each transaction.  Setting the workload context BEFORE entering a
 * {@code @Transactional} boundary routes that entire transaction to the chosen pool.
 * For {@code REQUIRES_NEW} transactions spawned within the same thread (e.g.
 * {@link com.firstclub.platform.scheduler.SchedulerExecutionRecorder}), the active
 * workload context is inherited because the ThreadLocal is still set.
 *
 * <h3>Default</h3>
 * When no context has been set, {@link #current()} returns {@link WorkloadType#API},
 * so all HTTP traffic uses the API pool without any explicit configuration.
 */
public final class WorkloadContext {

    private static final ThreadLocal<WorkloadType> CONTEXT = new ThreadLocal<>();

    private WorkloadContext() {}

    /** Returns the current workload type, defaulting to {@link WorkloadType#API}. */
    public static WorkloadType current() {
        WorkloadType type = CONTEXT.get();
        return type != null ? type : WorkloadType.API;
    }

    /** Sets the workload type for the current thread. Returns the previous value. */
    public static WorkloadType set(WorkloadType type) {
        WorkloadType previous = CONTEXT.get();
        CONTEXT.set(type);
        return previous;
    }

    /** Clears the workload context (reverts to API default). */
    public static void clear() {
        CONTEXT.remove();
    }

    /**
     * Sets the workload type and returns an {@link AutoCloseable} that restores
     * the previous value on {@code close()}.  Designed for try-with-resources.
     *
     * @param type the workload type to activate
     * @return an {@link AutoCloseable} that restores the previous context on close
     */
    public static BoundContext with(WorkloadType type) {
        WorkloadType previous = CONTEXT.get();
        CONTEXT.set(type);
        return () -> {
            if (previous == null) {
                CONTEXT.remove();
            } else {
                CONTEXT.set(previous);
            }
        };
    }

    /** AutoCloseable marker for try-with-resources context scoping. */
    @FunctionalInterface
    public interface BoundContext extends AutoCloseable {
        @Override
        void close();
    }
}
