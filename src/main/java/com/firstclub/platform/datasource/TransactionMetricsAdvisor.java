package com.firstclub.platform.datasource;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.Advisor;
import org.springframework.aop.aspectj.AspectJExpressionPointcut;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Instruments {@code @Transactional} methods with duration histograms and long-transaction
 * detection.
 *
 * <h3>Metrics</h3>
 * <ul>
 *   <li>{@code db.transaction.duration} — Timer recording wall-clock time for every
 *       transactional method call.</li>
 *   <li>{@code db.transaction.long.total} — Counter incremented when a transaction
 *       exceeds {@link #LONG_TX_THRESHOLD_MS}.</li>
 * </ul>
 *
 * <p>Uses a Spring AOP {@link Advisor} that wraps all methods annotated with
 * {@code @Transactional} in any package under {@code com.firstclub}.  The advisor
 * runs after Spring's own {@code TransactionInterceptor}, so it measures the full
 * transaction boundary including commit/rollback.
 */
@Configuration
@RequiredArgsConstructor
@Slf4j
public class TransactionMetricsAdvisor {

    static final long LONG_TX_THRESHOLD_MS = 5_000;

    private final MeterRegistry meterRegistry;

    @Bean
    public Advisor transactionDurationAdvisor() {
        AspectJExpressionPointcut pointcut = new AspectJExpressionPointcut();
        pointcut.setExpression(
                "@annotation(org.springframework.transaction.annotation.Transactional) " +
                "&& within(com.firstclub..)");

        MethodInterceptor interceptor = new TransactionTimingInterceptor(meterRegistry);
        DefaultPointcutAdvisor advisor = new DefaultPointcutAdvisor(pointcut, interceptor);
        advisor.setOrder(Integer.MAX_VALUE - 1);
        return advisor;
    }

    private static class TransactionTimingInterceptor implements MethodInterceptor {

        private final MeterRegistry registry;
        private final AtomicLong    longTxCount;

        TransactionTimingInterceptor(MeterRegistry registry) {
            this.registry    = registry;
            this.longTxCount = new AtomicLong(0);
            registry.gauge("db.transaction.long.total", longTxCount, AtomicLong::get);
        }

        @Override
        public Object invoke(MethodInvocation invocation) throws Throwable {
            long start = System.currentTimeMillis();
            try {
                return invocation.proceed();
            } finally {
                long elapsed = System.currentTimeMillis() - start;
                Timer.builder("db.transaction.duration")
                        .tag("class",  invocation.getMethod().getDeclaringClass().getSimpleName())
                        .tag("method", invocation.getMethod().getName())
                        .register(registry)
                        .record(Duration.ofMillis(elapsed));

                if (elapsed > LONG_TX_THRESHOLD_MS) {
                    longTxCount.incrementAndGet();
                    log.warn("[LONG-TX] {}.{}() held transaction for {}ms (threshold={}ms)",
                            invocation.getMethod().getDeclaringClass().getSimpleName(),
                            invocation.getMethod().getName(),
                            elapsed, LONG_TX_THRESHOLD_MS);
                }
            }
        }
    }
}
