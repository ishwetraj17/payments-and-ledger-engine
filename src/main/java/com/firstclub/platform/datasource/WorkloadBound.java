package com.firstclub.platform.datasource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as belonging to a specific database workload segment.
 *
 * <p>The {@link WorkloadContextAspect} intercepts methods annotated with this
 * annotation and sets the {@link WorkloadContext} to the specified
 * {@link WorkloadType} BEFORE any {@code @Transactional} proxy acquires a
 * connection.  This ensures that the connection is drawn from the correct
 * HikariCP sub-pool.
 *
 * <h3>Usage</h3>
 * <pre>
 *   &#64;Scheduled(fixedRate = 60_000)
 *   &#64;Transactional
 *   &#64;WorkloadBound(WorkloadType.SCHEDULER)
 *   public void runBatch() { ... }
 * </pre>
 *
 * <h3>Ordering guarantee</h3>
 * {@link WorkloadContextAspect} uses {@code @Order(Ordered.HIGHEST_PRECEDENCE)},
 * which is numerically lower than Spring's default transaction interceptor order
 * ({@code Integer.MAX_VALUE}).  This ensures the workload context is set before
 * the transaction interceptor calls {@code DataSource.getConnection()}.
 *
 * @see WorkloadContextAspect
 * @see WorkloadContext
 * @see WorkloadType
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface WorkloadBound {

    /** The workload type (pool segment) for this method. */
    WorkloadType value();
}
