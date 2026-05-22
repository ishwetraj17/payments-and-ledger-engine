package com.firstclub.platform.datasource;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Sets the {@link WorkloadContext} routing key BEFORE Spring's transaction
 * interceptor calls {@code DataSource.getConnection()}.
 *
 * <p>{@code @Order(Ordered.HIGHEST_PRECEDENCE)} places this aspect numerically
 * below (i.e. outer to) Spring's {@code TransactionInterceptor}, which runs at
 * {@code Integer.MAX_VALUE}.  The call stack looks like:
 * <pre>
 *   WorkloadContextAspect.applyContext()   ← sets WorkloadType in ThreadLocal
 *     → TransactionInterceptor             ← calls DataSource.getConnection() → routed to correct pool
 *       → method body
 * </pre>
 *
 * @see WorkloadBound
 * @see WorkloadContext
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class WorkloadContextAspect {

    @Around("@annotation(com.firstclub.platform.datasource.WorkloadBound)")
    public Object applyContext(ProceedingJoinPoint pjp) throws Throwable {
        WorkloadBound annotation = ((MethodSignature) pjp.getSignature())
                .getMethod()
                .getAnnotation(WorkloadBound.class);
        try (var ignored = WorkloadContext.with(annotation.value())) {
            return pjp.proceed();
        }
    }
}
