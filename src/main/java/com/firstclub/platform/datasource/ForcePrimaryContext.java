package com.firstclub.platform.datasource;

/**
 * Thread-local flag that forces datasource routing to a primary pool, overriding any
 * read-replica routing set by {@link ReadRouteContext}.
 *
 * <p>Set by {@link ForcePrimaryAspect} when a method annotated with {@link ForcePrimary}
 * is invoked.  Consumed by {@link PoolSegmentedDataSource#determineCurrentLookupKey()}
 * before the replica check so that writes inside read-only service boundaries are
 * always directed to a primary.
 *
 * <h3>Try-with-resources pattern</h3>
 * <pre>
 *   try (var ctx = ForcePrimaryContext.asPrimary()) {
 *       return repository.saveAndFlush(entity);
 *   }
 * </pre>
 */
public final class ForcePrimaryContext {

    private static final ThreadLocal<Boolean> FORCE_PRIMARY = new ThreadLocal<>();

    private ForcePrimaryContext() {}

    /** Returns {@code true} when the current thread is inside a force-primary scope. */
    public static boolean isForcePrimary() {
        return Boolean.TRUE.equals(FORCE_PRIMARY.get());
    }

    /**
     * Activates force-primary routing for the current thread and returns an
     * {@link AutoCloseable} that clears it on close.
     */
    public static BoundPrimaryContext asPrimary() {
        FORCE_PRIMARY.set(Boolean.TRUE);
        return () -> FORCE_PRIMARY.remove();
    }

    /** Clears the force-primary flag. */
    public static void clear() {
        FORCE_PRIMARY.remove();
    }

    /** AutoCloseable marker for try-with-resources primary-routing scope. */
    @FunctionalInterface
    public interface BoundPrimaryContext extends AutoCloseable {
        @Override
        void close();
    }
}
