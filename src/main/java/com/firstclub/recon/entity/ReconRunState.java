package com.firstclub.recon.entity;

public enum ReconRunState {
    /** Reconciliation scan is in progress; do not start another for the same date. */
    RUNNING,
    /** Scan completed successfully; all mismatches were persisted. */
    COMPLETED,
    /** Scan failed with an exception; see error_message for details. */
    FAILED
}
