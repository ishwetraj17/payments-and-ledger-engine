package com.firstclub.platform.db.rls;

import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sets the PostgreSQL RLS tenant variable inside each merchant-scoped service
 * transaction. Transaction advice is ordered ahead of this aspect so that
 * {@code SET LOCAL} uses the transaction-bound connection.
 */
@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 1)
public class MerchantRlsTransactionAspect {

    private static final Pattern MERCHANT_PATH =
            Pattern.compile("^/api/v2/merchants/(\\d+)(?:/.*)?$");

    private final RlsTenantContextConfigurer tenantContextConfigurer;

    public MerchantRlsTransactionAspect(RlsTenantContextConfigurer tenantContextConfigurer) {
        this.tenantContextConfigurer = tenantContextConfigurer;
    }

    @Around("execution(* com.firstclub..*(..)) && " +
            "(@annotation(org.springframework.transaction.annotation.Transactional) || " +
            "@within(org.springframework.transaction.annotation.Transactional))")
    public Object applyTenantContext(ProceedingJoinPoint joinPoint) throws Throwable {
        Long merchantId = currentRequestMerchantId();
        if (merchantId != null
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            tenantContextConfigurer.applyMerchantContext(merchantId);
        }
        return joinPoint.proceed();
    }

    private Long currentRequestMerchantId() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servletAttributes)) {
            return null;
        }

        HttpServletRequest request = servletAttributes.getRequest();
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        String requestUri = request.getRequestURI();
        if (requestUri == null || !requestUri.startsWith(contextPath)) {
            return null;
        }

        Matcher matcher = MERCHANT_PATH.matcher(requestUri.substring(contextPath.length()));
        if (!matcher.matches()) {
            return null;
        }
        return Long.parseLong(matcher.group(1));
    }
}
