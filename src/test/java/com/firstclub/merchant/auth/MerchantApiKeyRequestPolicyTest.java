package com.firstclub.merchant.auth;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class MerchantApiKeyRequestPolicyTest {

    private final MerchantApiKeyRequestPolicy policy = new MerchantApiKeyRequestPolicy();

    @Test
    void resolvesReadAndWriteScopesForOwningMerchant() {
        MockHttpServletRequest request = request("GET", "/api/v2/merchants/42/customers/7");
        assertThat(policy.requiredScope(request, 42L)).contains(ApiScope.CUSTOMERS_READ);

        request = request("POST", "/api/v2/merchants/42/payment-intents/9/confirm");
        assertThat(policy.requiredScope(request, 42L)).contains(ApiScope.PAYMENTS_WRITE);
    }

    @Test
    void deniesDifferentMerchantAndUnrecognizedRoutes() {
        assertThat(policy.requiredScope(
                request("GET", "/api/v2/merchants/43/customers"), 42L)).isEmpty();
        assertThat(policy.requiredScope(
                request("GET", "/api/v2/admin/merchants"), 42L)).isEmpty();
        assertThat(policy.requiredScope(
                request("GET", "/api/v2/merchants/42/api-keys"), 42L)).isEmpty();
    }

    @Test
    void deniesOperationsWithoutAnExplicitScope() {
        assertThat(policy.requiredScope(
                request("GET", "/api/v2/merchants/42/refunds/5"), 42L)).isEmpty();
        assertThat(policy.requiredScope(
                request("POST", "/api/v2/merchants/42/invoices"), 42L)).isEmpty();
    }

    private static MockHttpServletRequest request(String method, String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setRequestURI(uri);
        return request;
    }
}
