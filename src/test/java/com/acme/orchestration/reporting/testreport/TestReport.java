package com.acme.orchestration.reporting.testreport;

import com.acme.orchestration.reporting.core.ReportDefinition;
import com.acme.orchestration.reporting.delivery.ReportFile;
import com.lowagie.text.Document;
import com.lowagie.text.Paragraph;
import com.lowagie.text.pdf.PdfWriter;
import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Test only: a second report type that plugs in through ReportDefinition alone (FR-15). */
public class TestReport implements ReportDefinition {

    public static final String REPORT_TYPE = "TEST";
    public static final String JOB_TYPE = "TEST_REPORT";

    @Override
    public String reportType() {
        return REPORT_TYPE;
    }

    @Override
    public String jobType() {
        return JOB_TYPE;
    }

    @Override
    public int prepare(LocalDate runDate) {
        return 0;
    }

    @Override
    public List<ReportFile> produce(LocalDate runDate, int runSeq) {
        return List.of(file("NORTH", "north", runDate), file("SOUTH", "south", runDate));
    }

    private static ReportFile file(String groupKey, String region, LocalDate runDate) {
        return new ReportFile(groupKey, Map.of("region", region), 1,
                () -> pdf("Test report " + region + " " + runDate));
    }

    private static byte[] pdf(String text) {
        var out = new ByteArrayOutputStream();
        var document = new Document();
        try {
            PdfWriter.getInstance(document, out);
            document.open();
            document.add(new Paragraph(text));
        } finally {
            if (document.isOpen()) {
                document.close();
            }
        }
        return out.toByteArray();
    }
}
