package com.firstclub.payments.dlq;

import java.time.LocalDateTime;

/**
 * Unified view DTO combining outbox and webhook DLQ entries for the
 * {@link UnifiedDlqController} admin API.
 *
 * @param queueType    "OUTBOX" or "WEBHOOK"
 * @param id           primary key of the DLQ entry
 * @param failureClass coarse classification from {@link DlqFailureClass}
 * @param createdAt    when the entry was created
 * @param ageSeconds   seconds since creation (computed server-side)
 * @param eventType    event type (WEBHOOK entries only; null for outbox)
 * @param errorMessage the stored error text
 */
public record DlqSummaryEntry(
        String        queueType,
        Long          id,
        String        failureClass,
        LocalDateTime createdAt,
        long          ageSeconds,
        String        eventType,
        String        errorMessage) {
}
