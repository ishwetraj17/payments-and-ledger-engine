package com.firstclub.platform.web;

import com.firstclub.platform.logging.StructuredLogFields;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for W3C {@code traceparent} extraction added in Phase A.
 * Complements the existing {@link CorrelationIdFilterTest}.
 */
@DisplayName("CorrelationIdFilter — traceparent header extraction")
class CorrelationIdFilterTraceparentTest {

    private static final String VALID_TRACEPARENT =
            "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final String VALID_TRACE_ID = "0af7651916cd43dd8448eb211c80319c";

    private CorrelationIdFilter filter;

    @BeforeEach
    void setUp() {
        filter = new CorrelationIdFilter();
        MDC.clear();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Nested
    @DisplayName("extractTraceId static helper")
    class ExtractTraceId {

        @Test
        @DisplayName("extracts trace ID from well-formed traceparent")
        void extractsFromValidTraceparent() {
            assertThat(CorrelationIdFilter.extractTraceId(VALID_TRACEPARENT))
                    .isEqualTo(VALID_TRACE_ID);
        }

        @Test
        @DisplayName("returns null for malformed traceparent with wrong segment count")
        void returnsNullForMalformed() {
            assertThat(CorrelationIdFilter.extractTraceId("00-tooshort")).isNull();
        }

        @Test
        @DisplayName("returns null when trace ID segment is not 32 hex chars")
        void returnsNullForShortTraceId() {
            assertThat(CorrelationIdFilter.extractTraceId("00-abc123-spanId-01")).isNull();
        }

        @Test
        @DisplayName("returns null for empty string")
        void returnsNullForEmpty() {
            assertThat(CorrelationIdFilter.extractTraceId("")).isNull();
        }
    }

    @Nested
    @DisplayName("resolveCorrelationId with traceparent")
    class ResolveWithTraceparent {

        @Test
        @DisplayName("uses traceparent trace ID when no X-Correlation-Id header present")
        void usesTraceparentWhenNoCorrelationId() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader(CorrelationIdFilter.HEADER_TRACEPARENT, VALID_TRACEPARENT);

            assertThat(filter.resolveCorrelationId(request)).isEqualTo(VALID_TRACE_ID);
        }

        @Test
        @DisplayName("X-Correlation-Id takes precedence over traceparent")
        void correlationIdTakesPrecedenceOverTraceparent() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader(CorrelationIdFilter.HEADER_NAME, "explicit-correlation-id");
            request.addHeader(CorrelationIdFilter.HEADER_TRACEPARENT, VALID_TRACEPARENT);

            assertThat(filter.resolveCorrelationId(request)).isEqualTo("explicit-correlation-id");
        }

        @Test
        @DisplayName("falls back to requestId when traceparent is malformed")
        void fallsBackToRequestIdOnMalformedTraceparent() {
            MDC.put(StructuredLogFields.REQUEST_ID, "req-fallback-id");
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader(CorrelationIdFilter.HEADER_TRACEPARENT, "malformed-value");

            assertThat(filter.resolveCorrelationId(request)).isEqualTo("req-fallback-id");
        }

        @Test
        @DisplayName("falls back to unknown when traceparent is malformed and no requestId")
        void fallsBackToUnknownWhenNothingAvailable() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader(CorrelationIdFilter.HEADER_TRACEPARENT, "bad");

            assertThat(filter.resolveCorrelationId(request)).isEqualTo("unknown");
        }
    }
}
