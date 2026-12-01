package com.acme.orchestration.reporting.delivery;

import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** One REPORT_DELIVERY row without its PDF content. FR-6, FR-9, FR-10, FR-12 */
public final class ReportDelivery {

    private final long deliveryId;
    private final String reportType;
    private final LocalDate runDate;
    private final String groupKey;
    private final Map<String, String> groupAttributes;
    private final String reportId;
    private final int runSeq;
    private final DeliveryStatus status;
    private final int itemCount;
    private final int pdfBytes;
    private final String pdfSha256;
    private final int attemptCount;
    private final int version;

    public ReportDelivery(long deliveryId, String reportType, LocalDate runDate, String groupKey,
            Map<String, String> groupAttributes, String reportId, int runSeq, DeliveryStatus status, int itemCount,
            int pdfBytes, String pdfSha256, int attemptCount, int version) {
        this.deliveryId = deliveryId;
        this.reportType = Objects.requireNonNull(reportType, "reportType");
        this.runDate = Objects.requireNonNull(runDate, "runDate");
        this.groupKey = Objects.requireNonNull(groupKey, "groupKey");
        this.groupAttributes = Collections.unmodifiableMap(
                new LinkedHashMap<>(Objects.requireNonNull(groupAttributes, "groupAttributes")));
        this.reportId = Objects.requireNonNull(reportId, "reportId");
        this.runSeq = runSeq;
        this.status = Objects.requireNonNull(status, "status");
        this.itemCount = itemCount;
        this.pdfBytes = pdfBytes;
        this.pdfSha256 = Objects.requireNonNull(pdfSha256, "pdfSha256");
        this.attemptCount = attemptCount;
        this.version = version;
    }

    public long getDeliveryId() {
        return deliveryId;
    }

    public String getReportType() {
        return reportType;
    }

    public LocalDate getRunDate() {
        return runDate;
    }

    public String getGroupKey() {
        return groupKey;
    }

    public Map<String, String> getGroupAttributes() {
        return groupAttributes;
    }

    public String getReportId() {
        return reportId;
    }

    public int getRunSeq() {
        return runSeq;
    }

    public DeliveryStatus getStatus() {
        return status;
    }

    public int getItemCount() {
        return itemCount;
    }

    public int getPdfBytes() {
        return pdfBytes;
    }

    public String getPdfSha256() {
        return pdfSha256;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public int getVersion() {
        return version;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ReportDelivery)) {
            return false;
        }
        ReportDelivery other = (ReportDelivery) o;
        return deliveryId == other.deliveryId
                && runSeq == other.runSeq
                && itemCount == other.itemCount
                && pdfBytes == other.pdfBytes
                && attemptCount == other.attemptCount
                && version == other.version
                && Objects.equals(reportType, other.reportType)
                && Objects.equals(runDate, other.runDate)
                && Objects.equals(groupKey, other.groupKey)
                && Objects.equals(groupAttributes, other.groupAttributes)
                && Objects.equals(reportId, other.reportId)
                && Objects.equals(status, other.status)
                && Objects.equals(pdfSha256, other.pdfSha256);
    }

    @Override
    public int hashCode() {
        return Objects.hash(deliveryId, reportType, runDate, groupKey, groupAttributes, reportId, runSeq, status,
                itemCount, pdfBytes, pdfSha256, attemptCount, version);
    }

    @Override
    public String toString() {
        return "ReportDelivery{deliveryId=" + deliveryId + ", reportType=" + reportType + ", runDate=" + runDate
                + ", groupKey=" + groupKey + ", groupAttributes=" + groupAttributes + ", reportId=" + reportId
                + ", runSeq=" + runSeq + ", status=" + status + ", itemCount=" + itemCount
                + ", pdfBytes=" + pdfBytes + ", pdfSha256=" + pdfSha256 + ", attemptCount=" + attemptCount
                + ", version=" + version + "}";
    }
}
