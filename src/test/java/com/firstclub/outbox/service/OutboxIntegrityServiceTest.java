package com.firstclub.outbox.service;

import com.firstclub.outbox.entity.OutboxEvent;
import org.junit.jupiter.api.*;

import static org.assertj.core.api.Assertions.*;

@DisplayName("OutboxIntegrityService Unit Tests")
class OutboxIntegrityServiceTest {

    private final OutboxIntegrityService service = new OutboxIntegrityService();

    // ─── computeChecksum ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("computeChecksum()")
    class ComputeChecksum {

        @Test
        @DisplayName("returns 64-character hex string (SHA-256 digest)")
        void returnsHex64() {
            String checksum = service.computeChecksum("{\"amount\":100}");
            assertThat(checksum).hasSize(64).matches("[0-9a-f]+");
        }

        @Test
        @DisplayName("same input always produces same checksum (deterministic)")
        void deterministic() {
            String payload = "{\"id\":1,\"status\":\"PENDING\"}";
            assertThat(service.computeChecksum(payload))
                    .isEqualTo(service.computeChecksum(payload));
        }

        @Test
        @DisplayName("different inputs produce different checksums")
        void differentInputs() {
            assertThat(service.computeChecksum("{\"a\":1}"))
                    .isNotEqualTo(service.computeChecksum("{\"a\":2}"));
        }

        @Test
        @DisplayName("empty string produces a valid checksum")
        void emptyString() {
            String cs = service.computeChecksum("");
            // SHA-256 of empty string is known
            assertThat(cs).isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        }

        @Test
        @DisplayName("checksum is lowercase hex")
        void lowercaseHex() {
            String cs = service.computeChecksum("test");
            assertThat(cs).isEqualTo(cs.toLowerCase());
        }
    }

    // ─── verify ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("verify()")
    class Verify {

        @Test
        @DisplayName("returns true when checksum matches payload")
        void matchingChecksum() {
            OutboxEvent event = eventWithPayload("{\"id\":1}");
            event.setPayloadChecksum(service.computeChecksum(event.getPayload()));

            assertThat(service.verify(event)).isTrue();
        }

        @Test
        @DisplayName("returns false when stored checksum does not match payload")
        void mismatchedChecksum() {
            OutboxEvent event = eventWithPayload("{\"id\":1}");
            event.setPayloadChecksum("0000000000000000000000000000000000000000000000000000000000000000");

            assertThat(service.verify(event)).isFalse();
        }

        @Test
        @DisplayName("returns true when payloadChecksum is null (pre-V88 row)")
        void nullChecksumPassesThrough() {
            OutboxEvent event = eventWithPayload("{\"id\":1}");
            event.setPayloadChecksum(null);

            assertThat(service.verify(event)).isTrue();
        }

        @Test
        @DisplayName("returns true for empty payload with correct checksum")
        void emptyPayloadWithCorrectChecksum() {
            OutboxEvent event = eventWithPayload("");
            event.setPayloadChecksum(service.computeChecksum(""));

            assertThat(service.verify(event)).isTrue();
        }

        @Test
        @DisplayName("returns false when payload was tampered after checksum was set")
        void tamperedPayload() {
            OutboxEvent event = eventWithPayload("{\"amount\":100}");
            event.setPayloadChecksum(service.computeChecksum("{\"amount\":100}"));
            event.setPayload("{\"amount\":9999}");

            assertThat(service.verify(event)).isFalse();
        }
    }

    private OutboxEvent eventWithPayload(String payload) {
        OutboxEvent e = new OutboxEvent();
        e.setId(1L);
        e.setEventType("TEST");
        e.setPayload(payload);
        return e;
    }
}
