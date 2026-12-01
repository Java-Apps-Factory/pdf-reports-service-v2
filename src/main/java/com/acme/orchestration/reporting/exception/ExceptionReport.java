package com.acme.orchestration.reporting.exception;

import com.acme.orchestration.reporting.core.ReportDefinition;
import com.acme.orchestration.reporting.delivery.ReportFile;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.stereotype.Component;

/** The daily exception report: resolution sync, then one lazy PDF per court type + FIPS. FR-2, FR-3, FR-4, FR-15 */
@Component
class ExceptionReport implements ReportDefinition {

    static final String REPORT_TYPE = "EXCEPTION";
    static final String JOB_TYPE = "EXCEPTION_REPORT";

    private final OrderExceptionRepository repository;
    private final ExceptionGrouper grouper;
    private final ExceptionReportPdfBuilder pdfBuilder;
    private final List<String> resolvedStatuses;
    private final int settleMinutes;

    ExceptionReport(OrderExceptionRepository repository, ExceptionGrouper grouper,
            ExceptionReportPdfBuilder pdfBuilder, ExceptionReportProperties properties) {
        this.repository = repository;
        this.grouper = grouper;
        this.pdfBuilder = pdfBuilder;
        this.resolvedStatuses = properties.getResolution().getResolvedCaseItemStatuses();
        this.settleMinutes = Math.toIntExact(properties.getResolution().getSettleWindow().toMinutes());
    }

    @Override
    public String reportType() {
        return REPORT_TYPE;
    }

    @Override
    public String jobType() {
        return JOB_TYPE;
    }

    /** Resolves exceptions whose case item is resolved, one auto-committed chunk at a time, until none is left. */
    @Override
    public int prepare(LocalDate runDate) {
        int total = 0;
        int resolved;
        do {
            resolved = repository.resolveChunk(resolvedStatuses, settleMinutes);
            total += resolved;
        } while (resolved > 0);
        return total;
    }

    @Override
    public List<ReportFile> produce(LocalDate runDate, int runSeq) {
        List<ReportGroup> groups = grouper.group(repository.findReportable(resolvedStatuses));
        var files = new ArrayList<ReportFile>(groups.size());
        for (ReportGroup group : groups) {
            var attributes = new LinkedHashMap<String, String>();
            attributes.put("courtTypeCode", group.getCourtTypeCode());
            attributes.put("fipsCode", group.getFipsCode());
            files.add(new ReportFile(group.getCourtTypeCode() + "-" + group.getFipsCode(), attributes,
                    group.exceptionCount(), () -> pdfBuilder.build(group, runDate, runSeq)));
        }
        return List.copyOf(files);
    }
}
