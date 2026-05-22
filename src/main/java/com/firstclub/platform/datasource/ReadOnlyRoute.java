package com.firstclub.platform.datasource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as eligible for read-replica routing.
 *
 * <p>When {@code app.datasource.replica.enabled=true} and a replica datasource
 * is configured, the {@link ReadRouteAspect} will route the connection to the
 * replica pool for the duration of the annotated method.  When no replica is
 * configured, the method executes against the primary (safe fallback).
 *
 * <h3>Constraints</h3>
 * <ul>
 *   <li>Only use on read-only service methods.  Writing to a replica throws a
 *       {@code ReadOnlyTransactionException} at the DB level.</li>
 *   <li>Must be placed on a Spring-managed bean (not on a {@code final} or
 *       {@code private} method) so the AOP proxy intercepts the call.</li>
 *   <li>Set {@code @Transactional(readOnly = true)} together with this
 *       annotation to signal intent to the JPA layer as well.</li>
 * </ul>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ReadOnlyRoute {
}
