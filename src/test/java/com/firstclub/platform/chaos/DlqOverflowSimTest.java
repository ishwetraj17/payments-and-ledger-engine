package com.firstclub.platform.chaos;

import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry;
import com.firstclub.notifications.webhooks.dlq.entity.WebhookDlqEntry.WebhookDlqStatus;
import com.firstclub.notifications.webhooks.dlq.repository.WebhookDlqRepository;
import com.firstclub.payments.dlq.DlqAgeMetrics;
import com.firstclub.payments.dlq.DlqFailureClass;
import com.firstclub.payments.dlq.PoisonMessageClassifier;
import com.firstclub.payments.entity.DeadLetterMessage;
import com.firstclub.payments.repository.DeadLetterMessageRepository;
import com.firstclub.platform.health.DlqDepthHealthIndicator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.boot.actuate.health.Status;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Unit-level chaos tests for DLQ overflow behavior.
 *
 * <p>Simulates bulk DLQ growth scenarios to verify:
 * <ul>
 *   <li>{@link DlqDepthHealthIndicator} returns DOWN when depth exceeds the threshold.</li>
 *   <li>{@link DlqAgeMetrics} returns the correct oldest-age from mock data.</li>
 *   <li>{@link PoisonMessageClassifier} correctly classifies all failure types under
 *       bulk load (100 entries of each category).</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("DlqOverflowSimTest — DLQ depth, age, and classification under load")
class DlqOverflowSimTest {

    @Mock private DeadLetterMessageRepository deadLetterRepo;
    @Mock private WebhookDlqRepository        webhookDlqRepo;

    private DlqDepthHealthIndicator healthIndicator;
    private DlqAgeMetrics           ageMetrics;
    private PoisonMessageClassifier classifier;
    private SimpleMeterRegistry     registry;

    @BeforeEach
    void setUp() {
        healthIndicator = new DlqDepthHealthIndicator(deadLetterRepo);
        registry        = new SimpleMeterRegistry();
        ageMetrics      = new DlqAgeMetrics(deadLetterRepo, webhookDlqRepo, registry);
        ageMetrics.registerMetrics();
        classifier      = new PoisonMessageClassifier();
    }

    // ── DlqDepthHealthIndicator tests ─────────────────────────────────────────

    // DlqDepthHealthIndicator.DOWN_THRESHOLD = 50 (package-private — hardcoded here)
    private static final long DOWN_THRESHOLD = 50L;

    @Test
    @DisplayName("healthIndicator_atDownThreshold_returnsDown")
    void healthIndicator_atDownThreshold_returnsDown() {
        when(deadLetterRepo.count()).thenReturn(DOWN_THRESHOLD);

        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    @DisplayName("healthIndicator_bulkOverflow_500entries_returnsDown")
    void healthIndicator_bulkOverflow_returnsDown() {
        when(deadLetterRepo.count()).thenReturn(500L);

        var health = healthIndicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails().get("dlqDepth")).isEqualTo(500L);
    }

    @Test
    @DisplayName("healthIndicator_belowDownThreshold_returnsUnknown")
    void healthIndicator_belowThreshold_returnsUnknown() {
        when(deadLetterRepo.count()).thenReturn(DOWN_THRESHOLD - 1);

        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    @DisplayName("healthIndicator_emptyDlq_returnsUp")
    void healthIndicator_emptyDlq_returnsUp() {
        when(deadLetterRepo.count()).thenReturn(0L);

        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.UP);
    }

    // ── DlqAgeMetrics tests ───────────────────────────────────────────────────

    @Test
    @DisplayName("dlqAgeMetrics_oldestEntry_returnsCorrectAge")
    void dlqAgeMetrics_oldestEntry_returnsCorrectAge() {
        LocalDateTime oldest = LocalDateTime.now().minusHours(2);
        when(deadLetterRepo.findOldestCreatedAt()).thenReturn(List.of(oldest));
        when(webhookDlqRepo.findByStatus(WebhookDlqStatus.QUEUED)).thenReturn(List.of());

        // Use public refresh() which calls both internal refresh methods
        ageMetrics.refresh();

        long ageSeconds = ageMetrics.oldestOutboxDlqAgeSeconds.get();
        // Should be approximately 7200 seconds (2 hours) ± a few seconds for test execution
        assertThat(ageSeconds).isGreaterThan(7100L).isLessThan(7300L);
    }

    @Test
    @DisplayName("dlqAgeMetrics_emptyDlq_setsZeroAge")
    void dlqAgeMetrics_emptyDlq_setsZeroAge() {
        when(deadLetterRepo.findOldestCreatedAt()).thenReturn(List.of());
        when(webhookDlqRepo.findByStatus(WebhookDlqStatus.QUEUED)).thenReturn(List.of());

        ageMetrics.refresh();

        assertThat(ageMetrics.oldestOutboxDlqAgeSeconds.get()).isZero();
        assertThat(ageMetrics.oldestWebhookDlqAgeSeconds.get()).isZero();
    }

    @Test
    @DisplayName("dlqAgeMetrics_webhookOldestEntry_returnsCorrectAge")
    void dlqAgeMetrics_webhookOldestEntry_returnsCorrectAge() {
        WebhookDlqEntry entry = new WebhookDlqEntry();
        entry.setCreatedAt(LocalDateTime.now().minusMinutes(30));
        entry.setStatus(WebhookDlqStatus.QUEUED);

        when(webhookDlqRepo.findByStatus(WebhookDlqStatus.QUEUED)).thenReturn(List.of(entry));
        when(deadLetterRepo.findOldestCreatedAt()).thenReturn(List.of());

        ageMetrics.refresh();

        long ageSeconds = ageMetrics.oldestWebhookDlqAgeSeconds.get();
        assertThat(ageSeconds).isGreaterThan(1700L).isLessThan(1900L); // ~30 min
    }

    // ── PoisonMessageClassifier bulk tests ────────────────────────────────────

    @Test
    @DisplayName("poisonClassifier_classifiesAllFailureTypes_underBulkLoad")
    void poisonClassifier_classifiesAllFailureTypes_underBulkLoad() {
        record TestCase(String errorMessage, DlqFailureClass expectedClass) {}

        List<TestCase> cases = List.of(
            new TestCase("com.fasterxml.jackson.core.JsonParseException: Unexpected char",       DlqFailureClass.PERMANENT),
            new TestCase("MismatchedInputException: Cannot deserialize value",                   DlqFailureClass.PERMANENT),
            new TestCase("UnrecognizedPropertyException: Unrecognized field 'foo'",              DlqFailureClass.PERMANENT),
            new TestCase("ConstraintViolationException: duplicate key value",                    DlqFailureClass.PERMANENT),
            new TestCase("DataIntegrityViolationException: ORA-00001",                           DlqFailureClass.PERMANENT),
            new TestCase("LockAcquisitionException: could not obtain lock",                      DlqFailureClass.TRANSIENT),
            new TestCase("CannotAcquireLockException: lock timeout exceeded",                    DlqFailureClass.TRANSIENT),
            new TestCase("QueryTimeoutException: statement timeout",                             DlqFailureClass.TRANSIENT),
            new TestCase("SocketTimeoutException: Read timed out",                               DlqFailureClass.TRANSIENT),
            new TestCase("ConnectTimeoutException: connection timeout after 5000ms",             DlqFailureClass.TRANSIENT),
            new TestCase("gateway returned timeout after 30s",                                   DlqFailureClass.TRANSIENT),
            new TestCase("HTTP 400 Bad Request: validation failed for field amount",             DlqFailureClass.BUSINESS_REJECTED),
            new TestCase("bad request: currency code not supported",                             DlqFailureClass.BUSINESS_REJECTED),
            new TestCase("validation error: required field missing",                             DlqFailureClass.BUSINESS_REJECTED),
            new TestCase("upstream 500 Internal Server Error from payment gateway",              DlqFailureClass.EXTERNAL_DEPENDENCY),
            new TestCase("HTTP 503 service unavailable, retry after 60s",                       DlqFailureClass.EXTERNAL_DEPENDENCY),
            new TestCase("unknown failure — no pattern matches",                                 DlqFailureClass.UNKNOWN),
            new TestCase("",                                                                      DlqFailureClass.UNKNOWN),
            new TestCase(null,                                                                    DlqFailureClass.UNKNOWN)
        );

        // Run each test case 100 times to simulate bulk load
        for (TestCase tc : cases) {
            for (int i = 0; i < 100; i++) {
                DlqFailureClass result = classifier.classify(tc.errorMessage(), i + 1);
                assertThat(result)
                        .as("Expected %s for error: %s (attempt %d)", tc.expectedClass(), tc.errorMessage(), i + 1)
                        .isEqualTo(tc.expectedClass());
            }
        }
    }

    @Test
    @DisplayName("poisonClassifier_permanentFailures_neverRetried")
    void poisonClassifier_permanentFailures_neverRetried() {
        // Permanent failures should always classify as PERMANENT regardless of attempt count
        String permanentError = "DataIntegrityViolationException: unique constraint violated";
        for (int attempt = 1; attempt <= 20; attempt++) {
            assertThat(classifier.classify(permanentError, attempt))
                    .isEqualTo(DlqFailureClass.PERMANENT);
        }
    }

    @Test
    @DisplayName("poisonClassifier_transientFailures_classifiedConsistently")
    void poisonClassifier_transientFailures_classifiedConsistently() {
        String transientError = "SocketTimeoutException: connection timed out after 30000ms";
        for (int attempt = 1; attempt <= 20; attempt++) {
            assertThat(classifier.classify(transientError, attempt))
                    .isEqualTo(DlqFailureClass.TRANSIENT);
        }
    }
}
