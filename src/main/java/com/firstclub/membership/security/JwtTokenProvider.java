package com.firstclub.membership.security;

import io.jsonwebtoken.*;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.io.DecodingException;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.util.Date;
import java.util.stream.Collectors;

/**
 * Stateless JWT token provider.
 *
 * Generates and validates JWT access tokens and refresh tokens using HMAC-SHA256.
 * The secret must be at least 256 bits (32 bytes) for HS256.
 *
 * Access tokens: short-lived (app.jwt.expiration-ms, default 15 min).
 * Refresh tokens: longer-lived (app.jwt.refresh-expiration-ms, default 7 d),
 *                 identified by claim {@code type=refresh}.
 */
@Component
@Slf4j
public class JwtTokenProvider {

    /** Known dev-only fallback secret — used ONLY when JWT_SECRET env var is absent.
     *  Public so that {@code StartupValidationRunner} can detect and reject this value
     *  in non-dev/non-test profiles.
     */
    public static final String DEV_FALLBACK_SECRET =
        "Y2hhbmdlbWVpbnByb2R1Y3Rpb24tdGhpcy1pcy1hLWRldi1vbmx5LXNlY3JldC1rZXkh";

    @Value("${app.jwt.secret}")
    private String jwtSecret;

    @Value("${app.jwt.expiration-ms:900000}")
    private long jwtExpirationMs;

    /**
     * Warn loudly at startup if the application is using the insecure dev-only
     * JWT secret. In production the JWT_SECRET environment variable MUST be set
     * to a randomly generated 256-bit Base64 value.
     * Generate one with: {@code openssl rand -base64 32}
     */
    @PostConstruct
    void validateJwtSecret() {
        if (DEV_FALLBACK_SECRET.equals(jwtSecret)) {
            log.warn("JWT_SECRET is using the development-only fallback.");
        }
        signingKey();
    }

    @Value("${app.jwt.refresh-expiration-ms:604800000}")
    private long refreshExpirationMs;

    @Value("${app.jwt.issuer:payments-and-ledger-engine}")
    private String jwtIssuer;

    @Value("${app.jwt.audience:payments-and-ledger-api}")
    private String jwtAudience;

    private SecretKey signingKey() {
        try {
            byte[] keyBytes = Decoders.BASE64.decode(jwtSecret);
            if (keyBytes.length < 32) {
                throw new IllegalStateException("JWT_SECRET must decode to at least 32 bytes");
            }
            return Keys.hmacShaKeyFor(keyBytes);
        } catch (DecodingException | IllegalArgumentException e) {
            throw new IllegalStateException(
                    "JWT_SECRET must be a Base64-encoded key of at least 32 bytes", e);
        }
    }

    public String generateToken(Authentication authentication) {
        String username = authentication.getName();
        String roles = authentication.getAuthorities().stream()
            .map(GrantedAuthority::getAuthority)
            .collect(Collectors.joining(","));

        return Jwts.builder()
            .subject(username)
            .issuer(jwtIssuer)
            .claim("aud", jwtAudience)
            .claim("roles", roles)
            .claim("type", "access")
            .issuedAt(new Date())
            .expiration(new Date(System.currentTimeMillis() + jwtExpirationMs))
            .signWith(signingKey())
            .compact();
    }

    public String generateRefreshToken(Authentication authentication) {
        return Jwts.builder()
            .subject(authentication.getName())
            .issuer(jwtIssuer)
            .claim("aud", jwtAudience)
            .claim("type", "refresh")
            .issuedAt(new Date())
            .expiration(new Date(System.currentTimeMillis() + refreshExpirationMs))
            .signWith(signingKey())
            .compact();
    }

    public String getUsernameFromToken(String token) {
        return Jwts.parser()
            .verifyWith(signingKey())
            .build()
            .parseSignedClaims(token)
            .getPayload()
            .getSubject();
    }

    public Date getExpirationFromToken(String token) {
        return Jwts.parser()
            .verifyWith(signingKey())
            .build()
            .parseSignedClaims(token)
            .getPayload()
            .getExpiration();
    }

    public boolean isRefreshToken(String token) {
        return validateTokenType(token, "refresh");
    }

    public boolean validateRefreshToken(String token) {
        return validateTokenType(token, "refresh");
    }

    public boolean validateToken(String token) {
        return validateTokenType(token, "access");
    }

    private boolean validateTokenType(String token, String expectedType) {
        try {
            Claims claims = Jwts.parser()
                .verifyWith(signingKey())
                .requireIssuer(jwtIssuer)
                .requireAudience(jwtAudience)
                .build()
                .parseSignedClaims(token)
                .getPayload();
            return expectedType.equals(claims.get("type", String.class))
                    && claims.getSubject() != null
                    && claims.getExpiration() != null;
        } catch (JwtException | IllegalArgumentException e) {
            log.debug("JWT validation failed: {}", e.getMessage());
        } catch (IllegalStateException e) {
            log.error("JWT signing configuration is invalid", e);
        }
        return false;
    }
}
