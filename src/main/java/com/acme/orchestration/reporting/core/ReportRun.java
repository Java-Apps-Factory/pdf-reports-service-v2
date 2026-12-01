package com.acme.orchestration.reporting.core;

import java.time.LocalDate;
import java.util.Objects;

/** One REPORT_RUN row: a run of one report type on one run date. FR-10, FR-11 */
final class ReportRun {

    /** Lifecycle status of a run. FR-10, FR-11 */
    enum Status {
        IN_PROGRESS, COMPLETED, FAILED
    }

    private final long runId;
    private final String reportType;
    private final LocalDate runDate;
    private final int runSeq;
    private final Status status;

    ReportRun(long runId, String reportType, LocalDate runDate, int runSeq, Status status) {
        this.runId = runId;
        this.reportType = Objects.requireNonNull(reportType, "reportType");
        this.runDate = Objects.requireNonNull(runDate, "runDate");
        this.runSeq = runSeq;
        this.status = Objects.requireNonNull(status, "status");
    }

    long getRunId() {
        return runId;
    }

    String getReportType() {
        return reportType;
    }

    LocalDate getRunDate() {
        return runDate;
    }

    int getRunSeq() {
        return runSeq;
    }

    Status getStatus() {
        return status;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ReportRun)) {
            return false;
        }
        ReportRun other = (ReportRun) o;
        return runId == other.runId && runSeq == other.runSeq && reportType.equals(other.reportType)
                && runDate.equals(other.runDate) && status == other.status;
    }

    @Override
    public int hashCode() {
        return Objects.hash(runId, reportType, runDate, runSeq, status);
    }

    @Override
    public String toString() {
        return "ReportRun{runId=" + runId + ", reportType=" + reportType + ", runDate=" + runDate + ", runSeq="
                + runSeq + ", status=" + status + "}";
    }
}
