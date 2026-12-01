package com.acme.orchestration.reporting.core;

import com.acme.orchestration.reporting.delivery.ReportFile;
import java.time.LocalDate;
import java.util.List;

/** A report the reporting core can run and deliver. FR-1, FR-15 */
public interface ReportDefinition {
    /** Stored on runs and deliveries and sent as JMS reportType. Pattern [A-Z0-9_]{1,20}, e.g. "EXCEPTION". */
    String reportType();

    /** Value of the trigger message's jobType property that starts this report, e.g. "EXCEPTION_REPORT". */
    String jobType();

    /** Optional pre-step before producing files (exception report: resolution sync). Returns rows affected, 0 if none. */
    int prepare(LocalDate runDate);

    /** Loads and groups the data; returns one ReportFile per group. PDFs are NOT rendered here (ReportFile is lazy). */
    List<ReportFile> produce(LocalDate runDate, int runSeq);
}
