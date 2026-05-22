package com.firstclub.platform.datasource;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Forces the current thread's datasource routing to a primary (non-replica) pool,
 * overriding any {@link ReadOnlyRoute} annotation that may be active in the call stack.
 *
 * <p>Use this on write methods that are nested inside a read-only service boundary, or on
 * any method that requires strong read-after-write consistency and cannot tolerate replica lag.
 *
 * <p>{@link ForcePrimaryAspect} intercepts annotated methods and sets
 * {@link ForcePrimaryContext} before the method executes. The
 * {@link PoolSegmentedDataSource} checks this flag first at connection-acquisition time.
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ForcePrimary {
}
