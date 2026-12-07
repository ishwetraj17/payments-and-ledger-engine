package com.firstclub.membership.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenProviderTest {

    private static final String TEST_SECRET =
            "MDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDA=";

    private JwtTokenProvider provider;

    @BeforeEach
    void setUp() {
        provider = provider("payments-and-ledger-api");
    }

    @Test
    void accessTokenIsAcceptedOnlyAsAccessToken() {
        String accessToken = provider.generateToken(authentication());

        assertThat(provider.validateToken(accessToken)).isTrue();
        assertThat(provider.validateRefreshToken(accessToken)).isFalse();
    }

    @Test
    void refreshTokenIsAcceptedOnlyByRefreshFlow() {
        String refreshToken = provider.generateRefreshToken(authentication());

        assertThat(provider.validateRefreshToken(refreshToken)).isTrue();
        assertThat(provider.validateToken(refreshToken)).isFalse();
    }

    @Test
    void rejectsTokenIssuedForAnotherAudience() {
        String token = provider("different-api").generateToken(authentication());

        assertThat(provider.validateToken(token)).isFalse();
    }

    @Test
    void rejectsInvalidBase64OrTooShortSigningKeysAtStartup() {
        ReflectionTestUtils.setField(provider, "jwtSecret", "not-base64");

        assertThatThrownBy(provider::validateJwtSecret)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Base64-encoded key");

        ReflectionTestUtils.setField(provider, "jwtSecret", "YWJj");
        assertThatThrownBy(provider::validateJwtSecret)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes");
    }

    private static JwtTokenProvider provider(String audience) {
        JwtTokenProvider tokenProvider = new JwtTokenProvider();
        ReflectionTestUtils.setField(tokenProvider, "jwtSecret", TEST_SECRET);
        ReflectionTestUtils.setField(tokenProvider, "jwtIssuer", "payments-and-ledger-engine");
        ReflectionTestUtils.setField(tokenProvider, "jwtAudience", audience);
        ReflectionTestUtils.setField(tokenProvider, "jwtExpirationMs", 900_000L);
        ReflectionTestUtils.setField(tokenProvider, "refreshExpirationMs", 604_800_000L);
        return tokenProvider;
    }

    private static UsernamePasswordAuthenticationToken authentication() {
        return new UsernamePasswordAuthenticationToken(
                "merchant@example.test", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    }
}
