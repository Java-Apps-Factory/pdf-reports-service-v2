package com.acme.orchestration.reporting.support;

/** Log event codes written as the first key of every reporting log line. FR-13 */
public final class LogEvents {

    public static final String RPT_TRIGGER_IGNORED = "RPT_TRIGGER_IGNORED";
    public static final String RPT_PREPARE_FAILED = "RPT_PREPARE_FAILED";
    public static final String RPT_RUN_COMPLETED = "RPT_RUN_COMPLETED";
    public static final String RPT_RUN_FAILED = "RPT_RUN_FAILED";
    public static final String RPT_PDF_FAILED = "RPT_PDF_FAILED";
    public static final String RPT_SEND_SKIPPED = "RPT_SEND_SKIPPED";
    public static final String RPT_SEND_FAILED = "RPT_SEND_FAILED";
    public static final String RPT_SIZE_EXCEEDED = "RPT_SIZE_EXCEEDED";
    public static final String RPT_ACK_UNKNOWN = "RPT_ACK_UNKNOWN";
    public static final String RPT_ACK_STALE = "RPT_ACK_STALE";
    public static final String RPT_DELIVERY_FAILED_PERMANENT = "RPT_DELIVERY_FAILED_PERMANENT";
    public static final String RPT_LAYOUT_DEFAULT = "RPT_LAYOUT_DEFAULT";

    private LogEvents() {
    }
}
