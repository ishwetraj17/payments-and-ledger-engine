package com.firstclub.recon.entity;

public enum ReconMismatchStatus {
    OPEN,
    ACKNOWLEDGED,
    RESOLVED,
    IGNORED,
    /** Mismatch cannot be auto-resolved; requires human investigation. */
    REQUIRES_MANUAL_REVIEW,
    /** System automatically resolved the discrepancy (e.g. delayed ledger post now present). */
    AUTO_RESOLVED,
    /** Confirmed not a real discrepancy (e.g. timing window artefact). */
    FALSE_POSITIVE
}
