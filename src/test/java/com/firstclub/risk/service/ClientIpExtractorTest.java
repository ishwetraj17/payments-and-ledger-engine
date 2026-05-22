package com.firstclub.risk.service;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ClientIpExtractor}.
 */
@DisplayName("ClientIpExtractor — Unit Tests")
class ClientIpExtractorTest {

    private ClientIpExtractor extractor;

    @BeforeEach
    void setUp() {
        extractor = new ClientIpExtractor();
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Nested
    @DisplayName("extractIp — no request context")
    class NoRequestContext {

        @Test
        @DisplayName("returns empty when called off request thread")
        void noContext_returnsEmpty() {
            assertThat(extractor.extractIp()).isEmpty();
        }
    }

    @Nested
    @DisplayName("extractIp — X-Forwarded-For header")
    class XForwardedFor {

        @Test
        @DisplayName("single IP in XFF returns that IP")
        void singleXff_returnsThatIp() {
            bindRequest(withHeader("X-Forwarded-For", "203.0.113.1"));
            assertThat(extractor.extractIp()).contains("203.0.113.1");
        }

        @Test
        @DisplayName("first IP in XFF chain is returned (leftmost = client)")
        void multipleXff_returnsFirstIp() {
            bindRequest(withHeader("X-Forwarded-For", "203.0.113.1, 10.0.0.1, 172.16.0.1"));
            assertThat(extractor.extractIp()).contains("203.0.113.1");
        }

        @Test
        @DisplayName("XFF value with extra whitespace is trimmed")
        void xffWithWhitespace_isTrimmed() {
            bindRequest(withHeader("X-Forwarded-For", "  203.0.113.5  , 10.0.0.2"));
            assertThat(extractor.extractIp()).contains("203.0.113.5");
        }

        @Test
        @DisplayName("XFF takes precedence over X-Real-IP")
        void xffTakesPrecedenceOverXRealIp() {
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.addHeader("X-Forwarded-For", "203.0.113.10");
            req.addHeader("X-Real-IP", "10.0.0.99");
            bindRequest(req);
            assertThat(extractor.extractIp()).contains("203.0.113.10");
        }
    }

    @Nested
    @DisplayName("extractIp — X-Real-IP header")
    class XRealIp {

        @Test
        @DisplayName("X-Real-IP is used when no XFF")
        void xRealIp_usedWhenNoXff() {
            bindRequest(withHeader("X-Real-IP", "198.51.100.42"));
            assertThat(extractor.extractIp()).contains("198.51.100.42");
        }

        @Test
        @DisplayName("X-Real-IP is trimmed")
        void xRealIp_isTrimmed() {
            bindRequest(withHeader("X-Real-IP", "  198.51.100.42  "));
            assertThat(extractor.extractIp()).contains("198.51.100.42");
        }
    }

    @Nested
    @DisplayName("extractIp — fallback to RemoteAddr")
    class RemoteAddr {

        @Test
        @DisplayName("falls back to getRemoteAddr when no proxy headers")
        void noProxyHeaders_usesRemoteAddr() {
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.setRemoteAddr("192.0.2.55");
            bindRequest(req);
            assertThat(extractor.extractIp()).contains("192.0.2.55");
        }
    }

    @Nested
    @DisplayName("resolveClientIp — static helper edge cases")
    class ResolveClientIpEdgeCases {

        @Test
        @DisplayName("blank XFF falls through to RemoteAddr")
        void blankXff_fallsThrough() {
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.addHeader("X-Forwarded-For", "   ");
            req.setRemoteAddr("192.0.2.1");
            String ip = ClientIpExtractor.resolveClientIp(req);
            assertThat(ip).isEqualTo("192.0.2.1");
        }

        @Test
        @DisplayName("empty XFF first segment falls through to RemoteAddr")
        void emptyFirstXffSegment_fallsThrough() {
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.addHeader("X-Forwarded-For", ",10.0.0.1");
            req.setRemoteAddr("192.0.2.2");
            // Empty first segment — falls through to RemoteAddr
            String ip = ClientIpExtractor.resolveClientIp(req);
            // The empty first segment "" is empty, so falls through to X-Real-IP check then RemoteAddr
            assertThat(ip).isEqualTo("192.0.2.2");
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static MockHttpServletRequest withHeader(String name, String value) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(name, value);
        return req;
    }

    private static void bindRequest(HttpServletRequest req) {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }
}
