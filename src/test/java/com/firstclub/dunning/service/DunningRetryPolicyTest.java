package com.firstclub.dunning.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DunningRetryPolicyTest {

    @Test
    void classify_exception_returnsRetriableTransient() {
        assertThat(DunningRetryPolicy.classify("exception"))
                .isEqualTo(DunningRetryPolicy.RETRIABLE_TRANSIENT);
    }

    @Test
    void classify_declined_returnsTerminalDeclined() {
        assertThat(DunningRetryPolicy.classify("declined"))
                .isEqualTo(DunningRetryPolicy.TERMINAL_DECLINED);
    }

    @Test
    void classify_anyNonExceptionValue_returnsTerminalDeclined() {
        assertThat(DunningRetryPolicy.classify("insufficient_funds")).isEqualTo(DunningRetryPolicy.TERMINAL_DECLINED);
        assertThat(DunningRetryPolicy.classify("card_expired")).isEqualTo(DunningRetryPolicy.TERMINAL_DECLINED);
        assertThat(DunningRetryPolicy.classify("")).isEqualTo(DunningRetryPolicy.TERMINAL_DECLINED);
        assertThat(DunningRetryPolicy.classify(null)).isEqualTo(DunningRetryPolicy.TERMINAL_DECLINED);
    }

    @Test
    void circuitOpen_returnsRetriableCircuitOpen() {
        assertThat(DunningRetryPolicy.circuitOpen())
                .isEqualTo(DunningRetryPolicy.RETRIABLE_CIRCUIT_OPEN);
    }

    @Test
    void terminalDeclined_isNotRetriable() {
        assertThat(DunningRetryPolicy.TERMINAL_DECLINED.retriable).isFalse();
        assertThat(DunningRetryPolicy.TERMINAL_DECLINED.reasonCode).isEqualTo("terminal_declined");
    }

    @Test
    void retriableTransient_isRetriable() {
        assertThat(DunningRetryPolicy.RETRIABLE_TRANSIENT.retriable).isTrue();
        assertThat(DunningRetryPolicy.RETRIABLE_TRANSIENT.reasonCode).isEqualTo("retriable_transient");
    }

    @Test
    void retriableCircuitOpen_isRetriable() {
        assertThat(DunningRetryPolicy.RETRIABLE_CIRCUIT_OPEN.retriable).isTrue();
        assertThat(DunningRetryPolicy.RETRIABLE_CIRCUIT_OPEN.reasonCode).isEqualTo("retriable_circuit_open");
    }
}
