package com.firstclub.membership.config;

import org.junit.jupiter.api.Test;
import org.springframework.data.web.PageableHandlerMethodArgumentResolver;
import org.springframework.data.web.config.PageableHandlerMethodArgumentResolverCustomizer;

import static org.assertj.core.api.Assertions.assertThat;

class PageableConfigTest {

    static class TestableResolver extends PageableHandlerMethodArgumentResolver {
        public int exposedMaxPageSize() { return getMaxPageSize(); }
    }

    @Test
    void customizer_capsMaxPageSizeAtDefault200() {
        PageableConfig config = new PageableConfig();
        PageableHandlerMethodArgumentResolverCustomizer customizer =
                config.pageableSizeCapCustomizer();

        TestableResolver resolver = new TestableResolver();
        customizer.customize(resolver);

        assertThat(resolver.exposedMaxPageSize()).isEqualTo(200);
    }

    @Test
    void defaultMaxPageSize_isSmallEnoughToPreventScan() {
        PageableConfig config = new PageableConfig();
        PageableHandlerMethodArgumentResolverCustomizer customizer =
                config.pageableSizeCapCustomizer();

        TestableResolver resolver = new TestableResolver();
        resolver.setMaxPageSize(Integer.MAX_VALUE); // simulate uncapped default
        customizer.customize(resolver);

        // After customization, max must be at most 200 (prevents unbounded OFFSET scans)
        assertThat(resolver.exposedMaxPageSize()).isLessThanOrEqualTo(200);
    }
}

