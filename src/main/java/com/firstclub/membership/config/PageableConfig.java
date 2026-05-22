package com.firstclub.membership.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.web.config.PageableHandlerMethodArgumentResolverCustomizer;

/**
 * Caps the maximum page size a client can request via the {@code size} query parameter.
 * Without this, a caller can pass {@code ?size=100000} and trigger a massive OFFSET scan.
 */
@Configuration
public class PageableConfig {

    @Value("${app.pagination.max-page-size:200}")
    private int maxPageSize = 200;

    @Bean
    public PageableHandlerMethodArgumentResolverCustomizer pageableSizeCapCustomizer() {
        return resolver -> resolver.setMaxPageSize(maxPageSize);
    }
}
