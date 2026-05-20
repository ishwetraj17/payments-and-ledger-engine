package com.firstclub.merchant.auth;

import com.firstclub.merchant.auth.entity.MerchantApiKey;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;

import java.util.Collection;

/**
 * Immutable Spring Security authentication token for a successfully verified
 * merchant API key.
 *
 * <p>The principal is the {@link MerchantApiKey} entity — callers can access
 * {@code merchantId}, {@code mode}, and {@code status} without additional
 * repository lookups.
 *
 * <p>Credentials are always {@code null}; the raw key is never stored anywhere
 * after the hash comparison in {@link com.firstclub.merchant.auth.service.MerchantApiKeyService#authenticateApiKey}.
 */
public final class ApiKeyAuthenticationToken extends AbstractAuthenticationToken {

    private final MerchantApiKey apiKey;

    /**
     * Creates a fully-authenticated token.  Only call this after
     * {@link ApiKeyAuthenticator#authenticate} has verified the raw key.
     *
     * @param apiKey      the verified, active API key entity
     * @param authorities granted authorities derived from {@code apiKey.scopesJson}
     */
    public ApiKeyAuthenticationToken(MerchantApiKey apiKey,
                                     Collection<? extends GrantedAuthority> authorities) {
        super(authorities);
        this.apiKey = apiKey;
        setAuthenticated(true);
    }

    /** Returns {@code null} — raw key material is never retained. */
    @Override
    public Object getCredentials() {
        return null;
    }

    /** Returns the verified {@link MerchantApiKey} entity. */
    @Override
    public Object getPrincipal() {
        return apiKey;
    }
}
