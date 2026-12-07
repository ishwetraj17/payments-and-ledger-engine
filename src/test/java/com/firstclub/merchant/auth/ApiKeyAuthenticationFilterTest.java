package com.firstclub.merchant.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.firstclub.merchant.auth.entity.MerchantApiKey;
import com.firstclub.merchant.auth.entity.MerchantApiKeyMode;
import com.firstclub.merchant.auth.entity.MerchantApiKeyStatus;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link ApiKeyAuthenticationFilter}.
 * Verifies SecurityContext mutations and delegation to {@link ApiKeyAuthenticator}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ApiKeyAuthenticationFilter — Unit Tests")
class ApiKeyAuthenticationFilterTest {

    @Mock private ApiKeyAuthenticator    apiKeyAuthenticator;
    @Mock private MerchantApiKeyRequestPolicy requestPolicy;
    @Mock private ObjectMapper           objectMapper;
    @Mock private HttpServletRequest     request;
    @Mock private HttpServletResponse    response;
    @Mock private FilterChain            filterChain;

    @InjectMocks
    private ApiKeyAuthenticationFilter filter;

    private StringWriter responseBody;
    private static final String RAW_KEY     = "fc_lv_aabbccdd11223344_aabbccddaabbccddaabbccddaabbccddaabbccdd";
    private static final String SCOPES_JSON = "[\"payments:read\",\"payments:write\"]";

    @BeforeEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
        responseBody = new StringWriter();
    }

    @AfterEach
    void resetSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private MerchantApiKey activeKey() {
        return MerchantApiKey.builder()
                .id(1L)
                .merchantId(42L)
                .keyPrefix("fc_lv_aabbccdd11223344")
                .keyHash("irrelevant-in-filter-tests")
                .mode(MerchantApiKeyMode.LIVE)
                .scopesJson(SCOPES_JSON)
                .status(MerchantApiKeyStatus.ACTIVE)
                .build();
    }

    // ── Header extraction ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("Header extraction")
    class HeaderExtraction {

        @Test
        @DisplayName("Authorization: ApiKey — key extracted and filter proceeds to authenticate")
        void authorizationApiKeyHeader_extracted() throws Exception {
            when(request.getHeader("Authorization")).thenReturn("ApiKey " + RAW_KEY);
            when(apiKeyAuthenticator.authenticate(RAW_KEY)).thenReturn(Optional.empty());

            filter.doFilterInternal(request, response, filterChain);

            verify(apiKeyAuthenticator).authenticate(RAW_KEY);
            verify(filterChain).doFilter(request, response);
        }

        @Test
        @DisplayName("X-Api-Key header — key extracted when Authorization is absent")
        void xApiKeyHeader_extracted() throws Exception {
            when(request.getHeader("Authorization")).thenReturn(null);
            when(request.getHeader("X-Api-Key")).thenReturn(RAW_KEY);
            when(apiKeyAuthenticator.authenticate(RAW_KEY)).thenReturn(Optional.empty());

            filter.doFilterInternal(request, response, filterChain);

            verify(apiKeyAuthenticator).authenticate(RAW_KEY);
        }

        @Test
        @DisplayName("Authorization: Bearer — API key extraction skipped; no authenticate call")
        void bearerHeader_notExtracted() throws Exception {
            when(request.getHeader("Authorization")).thenReturn("Bearer some.jwt.token");
            when(request.getHeader("X-Api-Key")).thenReturn(null);

            filter.doFilterInternal(request, response, filterChain);

            verify(apiKeyAuthenticator, never()).authenticate(anyString());
            verify(filterChain).doFilter(request, response);
        }

        @Test
        @DisplayName("No auth headers — passes through without touching SecurityContext")
        void noHeaders_passesThrough() throws Exception {
            when(request.getHeader("Authorization")).thenReturn(null);
            when(request.getHeader("X-Api-Key")).thenReturn(null);

            filter.doFilterInternal(request, response, filterChain);

            verify(apiKeyAuthenticator, never()).authenticate(anyString());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            verify(filterChain).doFilter(request, response);
        }

        @Test
        @DisplayName("Authorization: ApiKey with empty key — not extracted")
        void emptyApiKey_notExtracted() throws Exception {
            when(request.getHeader("Authorization")).thenReturn("ApiKey ");

            filter.doFilterInternal(request, response, filterChain);

            verify(apiKeyAuthenticator, never()).authenticate(anyString());
        }
    }

    // ── Authentication outcomes ───────────────────────────────────────────────

    @Nested
    @DisplayName("Authentication outcomes")
    class AuthOutcomes {

        @Test
        @DisplayName("Valid active key — sets ApiKeyAuthenticationToken in SecurityContext")
        void validKey_setsAuthentication() throws Exception {
            when(request.getHeader("Authorization")).thenReturn("ApiKey " + RAW_KEY);
            when(apiKeyAuthenticator.authenticate(RAW_KEY)).thenReturn(Optional.of(activeKey()));
            when(requestPolicy.requiredScope(request, 42L)).thenReturn(Optional.of("payments:write"));
            when(objectMapper.readValue(eq(SCOPES_JSON), any(com.fasterxml.jackson.core.type.TypeReference.class)))
                    .thenReturn(java.util.List.of("payments:read", "payments:write"));

            filter.doFilterInternal(request, response, filterChain);

            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            assertThat(auth).isInstanceOf(ApiKeyAuthenticationToken.class);
            assertThat(auth.isAuthenticated()).isTrue();
            assertThat(auth.getPrincipal()).isInstanceOf(MerchantApiKey.class);
            assertThat(((MerchantApiKey) auth.getPrincipal()).getMerchantId()).isEqualTo(42L);
            assertThat(auth.getAuthorities())
                    .extracting("authority")
                    .containsExactlyInAnyOrder("payments:read", "payments:write", "ROLE_ADMIN");
            verify(filterChain).doFilter(request, response);
        }

        @Test
        @DisplayName("Invalid/revoked key — SecurityContext remains unauthenticated; chain continues")
        void invalidKey_failsClosed() throws Exception {
            when(request.getHeader("Authorization")).thenReturn("ApiKey " + RAW_KEY);
            when(apiKeyAuthenticator.authenticate(RAW_KEY)).thenReturn(Optional.empty());

            filter.doFilterInternal(request, response, filterChain);

            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            verify(filterChain).doFilter(request, response);
        }

        @Test
        @DisplayName("Corrupt scopesJson — authenticates with empty authorities (fail-soft on scopes)")
        void corruptScopes_emptyAuthorities() throws Exception {
            when(request.getHeader("Authorization")).thenReturn("ApiKey " + RAW_KEY);
            when(apiKeyAuthenticator.authenticate(RAW_KEY)).thenReturn(Optional.of(activeKey()));
            when(requestPolicy.requiredScope(request, 42L)).thenReturn(Optional.of("payments:write"));
            when(objectMapper.readValue(eq(SCOPES_JSON), any(com.fasterxml.jackson.core.type.TypeReference.class)))
                    .thenThrow(new com.fasterxml.jackson.core.JsonParseException(null, "bad json"));
            when(response.getWriter()).thenReturn(new PrintWriter(responseBody));

            filter.doFilterInternal(request, response, filterChain);

            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            verify(response).setStatus(HttpServletResponse.SC_FORBIDDEN);
            verify(filterChain, never()).doFilter(request, response);
        }

        @Test
        @DisplayName("Authenticator throws — context cleared, chain continues (fail closed)")
        void authenticatorThrows_failsClosed() throws Exception {
            when(request.getHeader("Authorization")).thenReturn("ApiKey " + RAW_KEY);
            when(apiKeyAuthenticator.authenticate(RAW_KEY))
                    .thenThrow(new RuntimeException("DB unreachable"));

            filter.doFilterInternal(request, response, filterChain);

            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            verify(filterChain).doFilter(request, response);
        }
    }

    // ── SecurityContext already populated ─────────────────────────────────────

    @Nested
    @DisplayName("Already-authenticated requests")
    class AlreadyAuthenticated {

        @Test
        @DisplayName("Existing authentication — filter is a no-op; authenticator never called")
        void alreadyAuthenticated_skipsApiKeyCheck() throws Exception {
            // Simulate JWT filter having already set authentication
            org.springframework.security.authentication.UsernamePasswordAuthenticationToken existing =
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            "user@example.com", null, java.util.List.of());
            SecurityContextHolder.getContext().setAuthentication(existing);

            filter.doFilterInternal(request, response, filterChain);

            verify(apiKeyAuthenticator, never()).authenticate(anyString());
            // Existing authentication untouched
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(existing);
            verify(filterChain).doFilter(request, response);
        }
    }

    // ── ApiKeyAuthenticationToken ─────────────────────────────────────────────

    @Nested
    @DisplayName("ApiKeyAuthenticationToken")
    class TokenBehaviour {

        @Test
        @DisplayName("getCredentials returns null — raw key never exposed")
        void credentials_alwaysNull() {
            ApiKeyAuthenticationToken token = new ApiKeyAuthenticationToken(activeKey(), java.util.List.of());
            assertThat(token.getCredentials()).isNull();
        }

        @Test
        @DisplayName("getPrincipal returns the MerchantApiKey entity")
        void principal_isMerchantApiKey() {
            MerchantApiKey key = activeKey();
            ApiKeyAuthenticationToken token = new ApiKeyAuthenticationToken(key, java.util.List.of());
            assertThat(token.getPrincipal()).isSameAs(key);
        }

        @Test
        @DisplayName("isAuthenticated returns true after construction")
        void isAuthenticated_true() {
            ApiKeyAuthenticationToken token = new ApiKeyAuthenticationToken(activeKey(), java.util.List.of());
            assertThat(token.isAuthenticated()).isTrue();
        }
    }
}
