package com.firstclub.platform.db.rls;

import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MerchantRlsTransactionAspectTest {

    private final RlsTenantContextConfigurer tenantConfigurer =
            mock(RlsTenantContextConfigurer.class);
    private final MerchantRlsTransactionAspect aspect =
            new MerchantRlsTransactionAspect(tenantConfigurer);

    @AfterEach
    void clearThreadContext() {
        RequestContextHolder.resetRequestAttributes();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void appliesMerchantContextInsideAnActiveTenantTransaction() throws Throwable {
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/context/api/v2/merchants/42/customers");
        request.setContextPath("/context");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        TransactionSynchronizationManager.setActualTransactionActive(true);

        ProceedingJoinPoint joinPoint = mock(ProceedingJoinPoint.class);
        when(joinPoint.proceed()).thenReturn("result");

        assertThat(aspect.applyTenantContext(joinPoint)).isEqualTo("result");
        verify(tenantConfigurer).applyMerchantContext(42L);
    }

    @Test
    void leavesNonTenantRoutesAndCallsWithoutTransactionAlone() throws Throwable {
        HttpServletRequest request = new MockHttpServletRequest(
                "GET", "/api/v2/admin/merchants");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        ProceedingJoinPoint joinPoint = mock(ProceedingJoinPoint.class);
        when(joinPoint.proceed()).thenReturn("result");

        assertThat(aspect.applyTenantContext(joinPoint)).isEqualTo("result");
        verifyNoInteractions(tenantConfigurer);
    }
}
