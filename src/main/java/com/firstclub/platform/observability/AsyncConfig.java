package com.firstclub.platform.observability;

import lombok.extern.slf4j.Slf4j;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Arrays;
import java.util.concurrent.Executor;

/**
 * Configures the default Spring {@code @Async} executor with:
 * <ul>
 *   <li>Named threads ({@code fc-async-N}) for easy heap dump / thread dump inspection.</li>
 *   <li>{@link MdcContextTaskDecorator} — propagates MDC (including OTel {@code traceId}
 *       and {@code spanId}) from the submitting thread into every async task.</li>
 *   <li>Bounded queue + caller-runs rejection policy to prevent unbounded memory growth.</li>
 * </ul>
 *
 * <h3>OTel trace continuity</h3>
 * With {@code micrometer-tracing-bridge-otel}, the current OTel span is stored in both
 * the {@code ObservationThreadLocalAccessor} context and MDC. Copying the MDC map is
 * sufficient to carry {@code traceId}/{@code spanId} into async threads for structured
 * logging correlation. For full span parent–child propagation across thread boundaries,
 * use {@code Observation.start()} + {@code Observation.openScope()} within the async task.
 */
@Configuration
@Slf4j
public class AsyncConfig implements AsyncConfigurer {

    @Value("${app.async.core-pool-size:4}")
    private int corePoolSize;

    @Value("${app.async.max-pool-size:16}")
    private int maxPoolSize;

    @Value("${app.async.queue-capacity:200}")
    private int queueCapacity;

    @Override
    public Executor getAsyncExecutor() {
        return buildExecutor();
    }

    @Bean(name = "taskExecutor")
    public ThreadPoolTaskExecutor taskExecutor() {
        return buildExecutor();
    }

    private ThreadPoolTaskExecutor buildExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix("fc-async-");
        executor.setTaskDecorator(new MdcContextTaskDecorator());
        executor.setRejectedExecutionHandler((r, pool) ->
            log.error("[ASYNC] Rejected task — executor saturated (active={} queue={})",
                pool.getActiveCount(), pool.getQueue().size()));
        executor.initialize();
        return executor;
    }

    @Override
    public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
        return (ex, method, params) ->
            log.error("[ASYNC] Uncaught exception in @Async method {}: {} — params={}",
                method.getName(), ex.getMessage(), Arrays.toString(params), ex);
    }
}
