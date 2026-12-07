package com.firstclub.merchant.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.firstclub.merchant.auth.entity.MerchantApiKey;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Spring Security filter that authenticates inbound requests carrying a
 * merchant API key.
 *
 * <p>Two header forms are accepted (consistent with {@link com.firstclub.platform.ratelimit.RateLimitInterceptor}):
 * <ul>
 *   <li>{@code Authorization: ApiKey <raw-key>} (preferred)</li>
 *   <li>{@code X-Api-Key: <raw-key>} (alternative)</li>
 * </ul>
 *
 * <p>If the JWT filter has already populated the {@link SecurityContextHolder},
 * this filter is a no-op for that request.
 *
 * <p>Failure is always closed: an unrecognised, revoked, or malformed key results
 * in no authentication being set.  The downstream Spring Security access-decision
 * machinery then enforces the {@code anyRequest().authenticated()} rule, returning
 * the existing 401 JSON response defined in {@link com.firstclub.membership.config.SecurityConfig}.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final String APIKEY_PREFIX  = "ApiKey ";
    private static final String XAPIKEY_HEADER = "X-Api-Key";

    private final ApiKeyAuthenticator apiKeyAuthenticator;
    private final ObjectMapper        objectMapper;
    private final MerchantApiKeyRequestPolicy requestPolicy;

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest  request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain         filterChain) throws ServletException, IOException {

        // JWT filter (or a prior call) already set authentication — nothing to do.
        if (SecurityContextHolder.getContext().getAuthentication() != null) {
            filterChain.doFilter(request, response);
            return;
        }

        String rawKey = extractApiKey(request);
        if (rawKey == null) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            Optional<MerchantApiKey> keyOpt = apiKeyAuthenticator.authenticate(rawKey);
            if (keyOpt.isEmpty()) {
                log.debug("API key authentication failed: key not found or revoked");
                filterChain.doFilter(request, response);
                return;
            }

            MerchantApiKey key = keyOpt.get();
            List<GrantedAuthority> authorities = parseAuthorities(key.getScopesJson(), key.getKeyPrefix());
            Optional<String> requiredScope = requestPolicy.requiredScope(request, key.getMerchantId());
            if (requiredScope.isEmpty()
                    || authorities.stream().noneMatch(a -> requiredScope.get().equals(a.getAuthority()))) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentType("application/json");
                response.getWriter().write(
                        "{\"errorCode\":\"API_KEY_SCOPE_DENIED\",\"message\":\"API key is not authorized for this merchant route\",\"httpStatus\":403}");
                return;
            }

            // Scoped merchant controllers currently use ROLE_ADMIN method guards.
            // This authority is added only after the route, tenant, and scope
            // checks above; unsupported routes are rejected by the filter.
            authorities = new java.util.ArrayList<>(authorities);
            authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
            ApiKeyAuthenticationToken auth = new ApiKeyAuthenticationToken(key, authorities);
            auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(auth);

            log.debug("API key authenticated: prefix={} merchant={} scopes={}",
                    key.getKeyPrefix(), key.getMerchantId(), authorities.size());

        } catch (Exception e) {
            // Exceptions inside a filter bypass Spring Security's entry point and
            // produce an unformatted 500. Fail closed: clear context and continue.
            log.error("Unexpected error during API key authentication — failing closed", e);
            SecurityContextHolder.clearContext();
        }

        filterChain.doFilter(request, response);
    }

    private String extractApiKey(HttpServletRequest request) {
        String authHeader = request.getHeader("Authorization");
        if (StringUtils.hasText(authHeader) && authHeader.startsWith(APIKEY_PREFIX)) {
            String key = authHeader.substring(APIKEY_PREFIX.length());
            return StringUtils.hasText(key) ? key : null;
        }
        String xApiKey = request.getHeader(XAPIKEY_HEADER);
        return StringUtils.hasText(xApiKey) ? xApiKey : null;
    }

    private List<GrantedAuthority> parseAuthorities(String scopesJson, String keyPrefix) {
        try {
            List<String> scopes = objectMapper.readValue(scopesJson, new TypeReference<>() {});
            return scopes.stream()
                    .<GrantedAuthority>map(SimpleGrantedAuthority::new)
                    .toList();
        } catch (Exception e) {
            log.warn("Failed to parse scopesJson for key prefix={} — granting no authorities", keyPrefix);
            return List.of();
        }
    }
}
