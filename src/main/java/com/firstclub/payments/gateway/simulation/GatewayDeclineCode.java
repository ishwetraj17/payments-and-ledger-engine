package com.firstclub.payments.gateway.simulation;

import com.firstclub.payments.entity.FailureCategory;

/**
 * Realistic payment gateway decline codes with their high-level failure category mapping.
 *
 * <p>These match the decline codes returned by real card networks and gateways
 * (Stripe, Razorpay, Braintree) so that the simulated gateway produces realistic
 * failure intelligence for the dunning engine's retry classification.
 */
public enum GatewayDeclineCode {

    // ── Permanent (non-retriable) decline codes ───────────────────────────────
    CARD_DECLINED          ("card_declined",              FailureCategory.ISSUER_DECLINE, false),
    INSUFFICIENT_FUNDS     ("insufficient_funds",         FailureCategory.ISSUER_DECLINE, false),
    EXPIRED_CARD           ("expired_card",               FailureCategory.ISSUER_DECLINE, false),
    STOLEN_CARD            ("stolen_card",                FailureCategory.RISK_BLOCK,     false),
    LOST_CARD              ("lost_card",                  FailureCategory.RISK_BLOCK,     false),
    RESTRICTED_CARD        ("restricted_card",            FailureCategory.ISSUER_DECLINE, false),
    BLOCKED_CARD           ("blocked_card",               FailureCategory.RISK_BLOCK,     false),
    INVALID_ACCOUNT        ("invalid_account",            FailureCategory.ISSUER_DECLINE, false),
    DO_NOT_HONOR           ("do_not_honor",               FailureCategory.ISSUER_DECLINE, false),
    DUPLICATE_TRANSACTION  ("duplicate_transaction",      FailureCategory.GATEWAY_ERROR,  false),

    // ── Transient (retriable) decline codes ──────────────────────────────────
    PROCESSING_ERROR       ("processing_error",           FailureCategory.GATEWAY_ERROR,  true),
    ISSUER_UNAVAILABLE     ("issuer_unavailable",         FailureCategory.NETWORK,        true),
    TRY_AGAIN_LATER        ("try_again_later",            FailureCategory.GATEWAY_ERROR,  true),

    // ── Authentication required ───────────────────────────────────────────────
    AUTHENTICATION_REQUIRED("authentication_required",    FailureCategory.ISSUER_DECLINE, false),

    // ── 3DS / SCA (Strong Customer Authentication) ───────────────────────────
    THREE_DS_REQUIRED       ("3ds_required",              FailureCategory.ISSUER_DECLINE, false),
    THREE_DS_CHALLENGE_FAILED("3ds_challenge_failed",     FailureCategory.ISSUER_DECLINE, false);

    private final String code;
    private final FailureCategory failureCategory;
    private final boolean retriable;

    GatewayDeclineCode(String code, FailureCategory failureCategory, boolean retriable) {
        this.code = code;
        this.failureCategory = failureCategory;
        this.retriable = retriable;
    }

    public String getCode()                     { return code; }
    public FailureCategory getFailureCategory() { return failureCategory; }
    public boolean isRetriable()                { return retriable; }
}
