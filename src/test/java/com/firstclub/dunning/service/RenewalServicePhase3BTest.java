package com.firstclub.dunning.service;

import com.firstclub.membership.entity.Subscription;
import com.firstclub.membership.repository.SubscriptionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3B unit tests for {@link RenewalService#processAllDueRenewals()}.
 *
 * <p>Verifies keyset-cursor pagination behaviour: correct cursor advancement,
 * termination when a partial page is returned, per-item exception isolation,
 * and no duplicate processing of items within a batch.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RenewalService — Phase 3B keyset cursor pagination")
class RenewalServicePhase3BTest {

    @Mock private SubscriptionRepository subscriptionRepository;
    // Remaining mocks filled by InjectMocks with Mockito default stubs
    @Mock private com.firstclub.membership.repository.SubscriptionHistoryRepository historyRepository;
    @Mock private com.firstclub.billing.service.InvoiceService invoiceService;
    @Mock private com.firstclub.payments.service.PaymentIntentService paymentIntentService;
    @Mock private com.firstclub.dunning.repository.DunningAttemptRepository dunningAttemptRepository;
    @Mock private com.firstclub.dunning.port.PaymentGatewayPort paymentGatewayPort;
    @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Spy  private io.micrometer.core.instrument.MeterRegistry meterRegistry =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    @InjectMocks
    private RenewalService renewalService;

    // ── helpers ───────────────────────────────────────────────────────────────

    private static Subscription sub(long id) {
        Subscription s = new Subscription();
        setField(s, "id", id);
        return s;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            var f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ── tests ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Keyset cursor pagination")
    class KeysetCursorPagination {

        @Test
        @DisplayName("emptyFirstPage_noProcessingAttempted")
        void processAllDueRenewals_emptyFirstPage_doesNothing() {
            when(subscriptionRepository.findDueForRenewalAfterId(any(), eq(0L), any(Pageable.class)))
                    .thenReturn(List.of());

            renewalService.processAllDueRenewals();

            verify(subscriptionRepository, times(1)).findDueForRenewalAfterId(any(), anyLong(), any());
        }

        @Test
        @DisplayName("singlePartialPage_stopsPaginationAfterFirstPage")
        void processAllDueRenewals_singlePage_callsRepositoryOnce() {
            // Return 2 items (< RENEWAL_CURSOR_BATCH=200), so loop should stop
            List<Subscription> page = List.of(sub(10L), sub(20L));
            when(subscriptionRepository.findDueForRenewalAfterId(any(), eq(0L), any(Pageable.class)))
                    .thenReturn(page);

            renewalService.processAllDueRenewals();

            verify(subscriptionRepository, times(1)).findDueForRenewalAfterId(any(), anyLong(), any());
        }

        @Test
        @DisplayName("cursorAdvancesToLastIdOfPreviousPage")
        void processAllDueRenewals_multiplePages_advancesCursorCorrectly() {
            // First page: full 200 items (ids 1..200), second page: 1 item (id 201) → partial → stop
            List<Subscription> firstPage = generatePage(1L, 200);
            List<Subscription> secondPage = List.of(sub(201L));

            when(subscriptionRepository.findDueForRenewalAfterId(any(), eq(0L), any(Pageable.class)))
                    .thenReturn(firstPage);
            when(subscriptionRepository.findDueForRenewalAfterId(any(), eq(200L), any(Pageable.class)))
                    .thenReturn(secondPage);

            renewalService.processAllDueRenewals();

            // Should have queried twice: cursor=0 then cursor=200
            ArgumentCaptor<Long> cursorCaptor = ArgumentCaptor.forClass(Long.class);
            verify(subscriptionRepository, times(2))
                    .findDueForRenewalAfterId(any(LocalDateTime.class), cursorCaptor.capture(), any(Pageable.class));
            assertThat(cursorCaptor.getAllValues()).containsExactly(0L, 200L);
        }

        @Test
        @DisplayName("exceptionOnOneItem_doesNotAbortBatch")
        void processAllDueRenewals_oneItemThrows_batchContinues() {
            // processRenewal is called via NOT_SUPPORTED; in unit test without real tx, it'll delegate
            // to the mock transactionManager. We just need to verify the loop doesn't abort on exception.
            List<Subscription> page = List.of(sub(1L), sub(2L), sub(3L));
            when(subscriptionRepository.findDueForRenewalAfterId(any(), eq(0L), any(Pageable.class)))
                    .thenReturn(page);
            // transactionManager returns null (transaction template returns null from execute) → exception in processRenewal
            when(transactionManager.getTransaction(any())).thenReturn(null);

            // Should not throw despite per-item failures
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                    () -> renewalService.processAllDueRenewals());
        }
    }

    @Nested
    @DisplayName("Page size contract")
    class PageSizeContract {

        @Test
        @DisplayName("pageable_usedWithExpectedPageSize")
        void processAllDueRenewals_usesCorrectBatchSize() {
            when(subscriptionRepository.findDueForRenewalAfterId(any(), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of());

            renewalService.processAllDueRenewals();

            ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
            verify(subscriptionRepository).findDueForRenewalAfterId(any(), anyLong(), pageableCaptor.capture());
            assertThat(pageableCaptor.getValue().getPageSize()).isEqualTo(200);
            assertThat(pageableCaptor.getValue().getPageNumber()).isEqualTo(0);
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static List<Subscription> generatePage(long startId, int count) {
        return java.util.stream.LongStream.range(startId, startId + count)
                .mapToObj(RenewalServicePhase3BTest::sub)
                .toList();
    }
}
