package com.firstclub.platform.datasource;

/**
 * Thread-local flag that signals the current call should be routed to a
 * read replica instead of the primary.
 *
 * <p>Set by {@link ReadRouteAspect} when a method annotated with
 * {@link ReadOnlyRoute} is invoked.  Consumed by
 * {@link PoolSegmentedDataSource#determineCurrentLookupKey()} to override the
 * workload-based routing key.
 *
 * <h3>Try-with-resources pattern</h3>
 * <pre>
 *   try (var ctx = ReadRouteContext.asReadOnly()) {
 *       return repository.findAll();
 *   }
 * </pre>
 */
public final class ReadRouteContext {

    private static final ThreadLocal<Boolean> READ_ONLY = new ThreadLocal<>();

    private ReadRouteContext() {}

    public static boolean isReadOnly() {
        return Boolean.TRUE.equals(READ_ONLY.get());
    }

    public static BoundReadContext asReadOnly() {
        READ_ONLY.set(Boolean.TRUE);
        return () -> READ_ONLY.remove();
    }

    public static void clear() {
        READ_ONLY.remove();
    }

    @FunctionalInterface
    public interface BoundReadContext extends AutoCloseable {
        @Override
        void close();
    }
}
