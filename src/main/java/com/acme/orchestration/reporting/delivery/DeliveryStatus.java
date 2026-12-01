package com.acme.orchestration.reporting.delivery;

/** Status of a delivery row and outcome of a delivery attempt (design §6). FR-7, FR-8, FR-9, FR-10 */
public enum DeliveryStatus {
    PENDING(false),
    SENT(false),
    ACKED(true),
    NACKED(false),
    TIMED_OUT(false),
    SEND_FAILED(false),
    FAILED_SIZE_EXCEEDED(true),
    FAILED_PERMANENT(true),
    NOT_REQUIRED(true);

    private final boolean isFinal;

    DeliveryStatus(boolean isFinal) {
        this.isFinal = isFinal;
    }

    /** Tells whether the status is final: only a same-day rerun producing the group again leaves it. */
    public boolean isFinal() {
        return isFinal;
    }
}
