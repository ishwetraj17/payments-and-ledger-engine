package com.firstclub.platform.datasource;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Sets {@link ReadRouteContext} to read-only for the duration of methods
 * annotated with {@link ReadOnlyRoute}.
 *
 * <p>Ordered at {@code HIGHEST_PRECEDENCE + 1} so it runs just outside
 * {@link WorkloadContextAspect} (HIGHEST_PRECEDENCE) and both run before
 * Spring's {@code TransactionInterceptor} (Integer.MAX_VALUE).  The
 * {@link PoolSegmentedDataSource} checks {@link ReadRouteContext} first at
 * connection-acquisition time.
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class ReadRouteAspect {

    @Around("@annotation(com.firstclub.platform.datasource.ReadOnlyRoute)")
    public Object routeToReplica(ProceedingJoinPoint pjp) throws Throwable {
        try (var ignored = ReadRouteContext.asReadOnly()) {
            return pjp.proceed();
        }
    }
}
