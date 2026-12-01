package com.acme.orchestration.reporting.exception;

import java.util.Objects;

/** One reportable exception: a row of the exception report PDF. FR-2, FR-4, FR-5 */
final class ReportableException {

    private final String courtTypeCode;
    private final String fipsCode;
    private final String codeSection;
    private final String orderId;
    private final String caseItemId;
    private final String subsystemCode;
    private final String errorCode;
    private final String errorMessage;
    private final String correlationId;

    ReportableException(String courtTypeCode, String fipsCode, String codeSection, String orderId, String caseItemId,
            String subsystemCode, String errorCode, String errorMessage, String correlationId) {
        this.courtTypeCode = Objects.requireNonNull(courtTypeCode, "courtTypeCode");
        this.fipsCode = Objects.requireNonNull(fipsCode, "fipsCode");
        this.codeSection = Objects.requireNonNull(codeSection, "codeSection");
        this.orderId = Objects.requireNonNull(orderId, "orderId");
        this.caseItemId = Objects.requireNonNull(caseItemId, "caseItemId");
        this.subsystemCode = Objects.requireNonNull(subsystemCode, "subsystemCode");
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        this.errorMessage = Objects.requireNonNull(errorMessage, "errorMessage");
        this.correlationId = correlationId;
    }

    String getCourtTypeCode() {
        return courtTypeCode;
    }

    String getFipsCode() {
        return fipsCode;
    }

    String getCodeSection() {
        return codeSection;
    }

    String getOrderId() {
        return orderId;
    }

    String getCaseItemId() {
        return caseItemId;
    }

    String getSubsystemCode() {
        return subsystemCode;
    }

    String getErrorCode() {
        return errorCode;
    }

    String getErrorMessage() {
        return errorMessage;
    }

    String getCorrelationId() {
        return correlationId;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ReportableException)) {
            return false;
        }
        ReportableException other = (ReportableException) o;
        return Objects.equals(courtTypeCode, other.courtTypeCode)
                && Objects.equals(fipsCode, other.fipsCode)
                && Objects.equals(codeSection, other.codeSection)
                && Objects.equals(orderId, other.orderId)
                && Objects.equals(caseItemId, other.caseItemId)
                && Objects.equals(subsystemCode, other.subsystemCode)
                && Objects.equals(errorCode, other.errorCode)
                && Objects.equals(errorMessage, other.errorMessage)
                && Objects.equals(correlationId, other.correlationId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(courtTypeCode, fipsCode, codeSection, orderId, caseItemId, subsystemCode, errorCode,
                errorMessage, correlationId);
    }

    @Override
    public String toString() {
        return "ReportableException{courtTypeCode=" + courtTypeCode + ", fipsCode=" + fipsCode
                + ", codeSection=" + codeSection + ", orderId=" + orderId + ", caseItemId=" + caseItemId
                + ", subsystemCode=" + subsystemCode + ", errorCode=" + errorCode + ", errorMessage=" + errorMessage
                + ", correlationId=" + correlationId + "}";
    }
}
