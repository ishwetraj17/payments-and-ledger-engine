package com.firstclub.platform.startup;

import com.firstclub.platform.chaos.FailureInjectionProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SandboxStartupBanner — Unit Tests")
class SandboxStartupBannerTest {

    private ListAppender<ILoggingEvent> captureLog(Class<?> clazz) {
        Logger logger = (Logger) LoggerFactory.getLogger(clazz);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private SandboxStartupBanner bannerWithInjection(boolean enabled,
                                                       int timeoutPct, int failurePct,
                                                       int latencyMs, int outboxPct) {
        FailureInjectionProperties props = new FailureInjectionProperties();
        props.setEnabled(enabled);
        props.setGatewayTimeoutRatePct(timeoutPct);
        props.setGatewayFailureRatePct(failurePct);
        props.setGatewayLatencyMs(latencyMs);
        props.setOutboxHandlerFailureRatePct(outboxPct);
        return new SandboxStartupBanner(props);
    }

    @Nested
    @DisplayName("Banner output — injection disabled")
    class InjectionDisabled {

        @Test
        @DisplayName("logs at WARN level")
        void logsAtWarnLevel() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(false, 0, 0, 0, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            assertThat(appender.list).anySatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.WARN));
        }

        @Test
        @DisplayName("banner contains SANDBOX MODE text")
        void containsSandboxModeText() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(false, 0, 0, 0, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("SANDBOX MODE");
        }

        @Test
        @DisplayName("banner states failure injection is disabled")
        void statesInjectionDisabled() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(false, 0, 0, 0, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("DISABLED");
        }

        @Test
        @DisplayName("banner does not contain FAILURE INJECTION ENABLED when disabled")
        void doesNotContainEnabledWhenDisabled() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(false, 0, 0, 0, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).doesNotContain("FAILURE INJECTION ENABLED");
        }
    }

    @Nested
    @DisplayName("Banner output — injection enabled")
    class InjectionEnabled {

        @Test
        @DisplayName("banner contains FAILURE INJECTION ENABLED section")
        void containsInjectionEnabledSection() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(true, 15, 5, 300, 10);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("FAILURE INJECTION ENABLED");
        }

        @Test
        @DisplayName("banner shows gateway timeout rate")
        void showsGatewayTimeoutRate() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(true, 15, 0, 0, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("15");
        }

        @Test
        @DisplayName("banner shows gateway failure rate")
        void showsGatewayFailureRate() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(true, 0, 25, 0, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("25");
        }

        @Test
        @DisplayName("banner shows outbox handler failure rate")
        void showsOutboxHandlerRate() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(true, 0, 0, 0, 20);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("20");
        }

        @Test
        @DisplayName("banner shows gateway latency value")
        void showsGatewayLatency() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(true, 0, 0, 500, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("500");
        }
    }

    @Nested
    @DisplayName("Banner structure")
    class BannerStructure {

        @Test
        @DisplayName("banner contains Grafana URL")
        void containsGrafanaUrl() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(false, 0, 0, 0, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("Grafana");
        }

        @Test
        @DisplayName("banner contains Chaos API reference")
        void containsChaosApiReference() throws Exception {
            SandboxStartupBanner banner = bannerWithInjection(false, 0, 0, 0, 0);
            ListAppender<ILoggingEvent> appender = captureLog(SandboxStartupBanner.class);

            banner.run(null);

            String logged = appender.list.get(0).getFormattedMessage();
            assertThat(logged).contains("Chaos API");
        }

        @Test
        @DisplayName("run() does not throw with null ApplicationArguments")
        void runWithNullArgs() {
            SandboxStartupBanner banner = bannerWithInjection(false, 0, 0, 0, 0);
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> banner.run(null));
        }
    }
}
