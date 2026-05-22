package com.firstclub.notifications.webhooks.dlq.repository;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;
import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry.WebhookDlqStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface WebhookDlqRepository extends JpaRepository<WebhookDlqEntry, Long> {

    Optional<WebhookDlqEntry> findByDeliveryId(Long deliveryId);

    List<WebhookDlqEntry> findByStatus(WebhookDlqStatus status);

    List<WebhookDlqEntry> findByMerchantIdAndStatus(Long merchantId, WebhookDlqStatus status);

    long countByStatus(WebhookDlqStatus status);

    @Query("""
            SELECT e FROM WebhookDlqEntry e
            WHERE (:merchantId IS NULL OR e.merchantId = :merchantId)
              AND (:status     IS NULL OR e.status     = :status)
            ORDER BY e.createdAt DESC
            """)
    List<WebhookDlqEntry> search(
            @Param("merchantId") Long merchantId,
            @Param("status")     WebhookDlqStatus status,
            Pageable pageable);

    /**
     * Returns delivery IDs already present in the DLQ to avoid duplicate ingestion.
     * Used by the poller's bulk-ingest path.
     */
    @Query("SELECT e.deliveryId FROM WebhookDlqEntry e WHERE e.deliveryId IN :deliveryIds")
    List<Long> findExistingDeliveryIds(@Param("deliveryIds") List<Long> deliveryIds);
}
