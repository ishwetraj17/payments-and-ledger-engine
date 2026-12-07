package com.firstclub.merchant.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Restricts API keys to supported merchant routes and the key's own merchant.
 * The controller layer currently uses ROLE_ADMIN guards; the API-key filter
 * grants that authority only after this narrower per-request policy succeeds.
 */
@Component
public class MerchantApiKeyRequestPolicy {

    private static final Pattern MERCHANT_PATH =
            Pattern.compile("^/api/v2/merchants/(\\d+)/(.*)$");

    public Optional<String> requiredScope(HttpServletRequest request, Long keyMerchantId) {
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        String requestUri = request.getRequestURI();
        if (requestUri == null || !requestUri.startsWith(contextPath)) {
            return Optional.empty();
        }

        Matcher path = MERCHANT_PATH.matcher(requestUri.substring(contextPath.length()));
        if (!path.matches()) {
            return Optional.empty();
        }

        long requestedMerchantId;
        try {
            requestedMerchantId = Long.parseLong(path.group(1));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        if (!requestedMerchantIdEquals(requestedMerchantId, keyMerchantId)) {
            return Optional.empty();
        }

        String resourcePath = "/" + path.group(2) + "/";
        String resource;
        String scopePrefix;
        if (resourcePath.contains("/payment-intents/")
                || resourcePath.contains("/payment-methods/")
                || resourcePath.contains("/mandates/")) {
            resource = "payments";
            scopePrefix = "payments";
        } else if (resourcePath.contains("/refunds/")) {
            resource = "refunds";
            scopePrefix = "refunds";
        } else if (resourcePath.contains("/customers/")) {
            resource = "customers";
            scopePrefix = "customers";
        } else if (resourcePath.contains("/subscriptions/")) {
            resource = "subscriptions";
            scopePrefix = "subscriptions";
        } else if (resourcePath.contains("/invoices/")) {
            resource = "invoices";
            scopePrefix = "invoices";
        } else {
            return Optional.empty();
        }

        boolean read = "GET".equalsIgnoreCase(request.getMethod())
                || "HEAD".equalsIgnoreCase(request.getMethod());
        if (!read && !"POST".equalsIgnoreCase(request.getMethod())
                && !"PUT".equalsIgnoreCase(request.getMethod())
                && !"PATCH".equalsIgnoreCase(request.getMethod())
                && !"DELETE".equalsIgnoreCase(request.getMethod())) {
            return Optional.empty();
        }

        String scope = scopePrefix + ":" + (read ? "read" : "write");
        if ("refunds".equals(resource) && read) {
            return Optional.empty();
        }
        if ("invoices".equals(resource) && !read) {
            return Optional.empty();
        }
        return Optional.of(scope);
    }

    private boolean requestedMerchantIdEquals(long requestedMerchantId, Long keyMerchantId) {
        return keyMerchantId != null && requestedMerchantId == keyMerchantId;
    }
}
