package com.firstclub.platform.datasource;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Sets {@link ForcePrimaryContext} for the duration of methods annotated with
 * {@link ForcePrimary}, overriding any read-replica routing already active on
 * the thread.
 *
 * <h3>Aspect ordering</h3>
 * <pre>
 *   HP   = WorkloadContextAspect  (outermost — sets workload pool)
 *   HP+1 = ReadRouteAspect        (sets read-only flag)
 *   HP+2 = ForcePrimaryAspect     (innermost — overrides read-only flag)
 *          → TransactionInterceptor (Integer.MAX_VALUE)
 *            → method body
 * </pre>
 * Because this aspect is the innermost wrapper before the transaction interceptor,
 * its context flag is visible when Spring acquires the datasource connection.
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class ForcePrimaryAspect {

    @Around("@annotation(com.firstclub.platform.datasource.ForcePrimary)")
    public Object routeToPrimary(ProceedingJoinPoint pjp) throws Throwable {
        try (var ignored = ForcePrimaryContext.asPrimary()) {
            return pjp.proceed();
        }
    }
}
