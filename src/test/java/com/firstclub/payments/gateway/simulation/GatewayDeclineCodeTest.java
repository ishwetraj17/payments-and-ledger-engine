package com.firstclub.payments.gateway.simulation;

import com.firstclub.payments.entity.FailureCategory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link GatewayDeclineCode}.
 */
@DisplayName("GatewayDeclineCode — Unit Tests")
class GatewayDeclineCodeTest {

    @Test
    @DisplayName("all decline codes have non-blank code strings")
    void allCodesHaveNonBlankString() {
        for (GatewayDeclineCode code : GatewayDeclineCode.values()) {
            assertThat(code.getCode())
                .as("code string for %s", code)
                .isNotBlank();
        }
    }

    @Test
    @DisplayName("all decline codes have a failure category")
    void allCodesHaveFailureCategory() {
        for (GatewayDeclineCode code : GatewayDeclineCode.values()) {
            assertThat(code.getFailureCategory())
                .as("failureCategory for %s", code)
                .isNotNull();
        }
    }

    @Test
    @DisplayName("stolen and lost cards map to RISK_BLOCK category")
    void stolenAndLostMapsToRiskBlock() {
        assertThat(GatewayDeclineCode.STOLEN_CARD.getFailureCategory()).isEqualTo(FailureCategory.RISK_BLOCK);
        assertThat(GatewayDeclineCode.LOST_CARD.getFailureCategory()).isEqualTo(FailureCategory.RISK_BLOCK);
        assertThat(GatewayDeclineCode.BLOCKED_CARD.getFailureCategory()).isEqualTo(FailureCategory.RISK_BLOCK);
    }

    @Test
    @DisplayName("transient codes are retriable")
    void transientCodesAreRetriable() {
        assertThat(GatewayDeclineCode.PROCESSING_ERROR.isRetriable()).isTrue();
        assertThat(GatewayDeclineCode.ISSUER_UNAVAILABLE.isRetriable()).isTrue();
        assertThat(GatewayDeclineCode.TRY_AGAIN_LATER.isRetriable()).isTrue();
    }

    @Test
    @DisplayName("permanent decline codes are not retriable")
    void permanentCodesAreNotRetriable() {
        assertThat(GatewayDeclineCode.CARD_DECLINED.isRetriable()).isFalse();
        assertThat(GatewayDeclineCode.INSUFFICIENT_FUNDS.isRetriable()).isFalse();
        assertThat(GatewayDeclineCode.STOLEN_CARD.isRetriable()).isFalse();
        assertThat(GatewayDeclineCode.AUTHENTICATION_REQUIRED.isRetriable()).isFalse();
    }

    @Test
    @DisplayName("card declined maps to ISSUER_DECLINE category")
    void cardDeclinedMapsToIssuerDecline() {
        assertThat(GatewayDeclineCode.CARD_DECLINED.getFailureCategory())
            .isEqualTo(FailureCategory.ISSUER_DECLINE);
    }

    @Test
    @DisplayName("network errors map to NETWORK category")
    void networkErrorsMapsToNetwork() {
        assertThat(GatewayDeclineCode.ISSUER_UNAVAILABLE.getFailureCategory())
            .isEqualTo(FailureCategory.NETWORK);
    }
}
