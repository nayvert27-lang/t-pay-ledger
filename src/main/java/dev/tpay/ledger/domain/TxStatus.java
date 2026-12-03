package dev.tpay.ledger.domain;

public enum TxStatus {
    /** Posted to the ledger. */
    COMPLETED,
    /** Posted, but later flagged by an anti-fraud rule. */
    FLAGGED,
    /** Status of a FRAUD_ALERT record. */
    BLOCKED
}
