package com.acme.orchestration.reporting.delivery;

import java.util.Objects;

/** One REPORT_DELIVERY_ATTEMPT row as needed to match an ack to its delivery. FR-8 */
final class DeliveryAttempt {

    private final long attemptId;
    private final long deliveryId;
    private final int runSeq;
    private final int attemptNo;
    private final String correlationId;

    DeliveryAttempt(long attemptId, long deliveryId, int runSeq, int attemptNo, String correlationId) {
        this.attemptId = attemptId;
        this.deliveryId = deliveryId;
        this.runSeq = runSeq;
        this.attemptNo = attemptNo;
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
    }

    long getAttemptId() {
        return attemptId;
    }

    long getDeliveryId() {
        return deliveryId;
    }

    int getRunSeq() {
        return runSeq;
    }

    int getAttemptNo() {
        return attemptNo;
    }

    String getCorrelationId() {
        return correlationId;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DeliveryAttempt)) {
            return false;
        }
        DeliveryAttempt other = (DeliveryAttempt) o;
        return attemptId == other.attemptId
                && deliveryId == other.deliveryId
                && runSeq == other.runSeq
                && attemptNo == other.attemptNo
                && Objects.equals(correlationId, other.correlationId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(attemptId, deliveryId, runSeq, attemptNo, correlationId);
    }

    @Override
    public String toString() {
        return "DeliveryAttempt{attemptId=" + attemptId + ", deliveryId=" + deliveryId + ", runSeq=" + runSeq
                + ", attemptNo=" + attemptNo + ", correlationId=" + correlationId + "}";
    }
}
