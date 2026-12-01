package com.acme.orchestration.reporting.exception;

import static com.acme.orchestration.reporting.exception.ExceptionTestFixtures.properties;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

class ExceptionReportPdfBuilderTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 21);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-21T15:30:00Z"),
            ZoneId.of("America/New_York"));

    private final ExceptionReportPdfBuilder builder = new ExceptionReportPdfBuilder(properties(), CLOCK);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(ExceptionReportPdfBuilder.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
    }

    @Test
    void producesA4LandscapePdfWithMetadata() throws IOException {
        byte[] pdf = builder.build(group("C", "51059", 3), DAY, 1);

        assertThat(new String(pdf, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");
        PdfReader reader = new PdfReader(pdf);
        Rectangle page = reader.getPageSizeWithRotation(1);
        assertThat(page.getWidth()).isEqualTo(842f);
        assertThat(page.getHeight()).isEqualTo(595f);
        assertThat(reader.getInfo()).containsEntry("Title", "EXCEPTION-2026-11-21-C-51059")
                .containsEntry("Subject", "EXCEPTION-2026-11-21-C-51059");
    }

    @ParameterizedTest
    @CsvSource({
        "G, General District Court Exception Report",
        "J, Juvenile and Domestic Relations District Court Exception Report",
        "C, Circuit Court Exception Report"})
    void eachCourtTypeShowsItsOwnTitleAndDefaultLabelsElsewhere(String court, String title) throws IOException {
        String text = text(builder.build(group(court, "51059", 3), DAY, 1));

        assertThat(text).startsWith(title + "\n")
                .contains("Court Type: " + court + "   FIPS: 51059   Report date: 2026-11-21", "Open exceptions: 3",
                        "Generated 2026-11-21 10:30 EST");
        assertThat(compact(text)).contains(compact("Code section Exceptions"),
                compact("Order ID Case Item ID Subsystem Error Code Message Correlation ID"), "Page1of1");
        assertThat(logs.list).isEmpty();
        writeSample(court, builder.build(group(court, "51059", 3), DAY, 2));
    }

    @Test
    void unknownCourtTypeShowsDefaultTitleAndLogsLayoutDefault() throws IOException {
        String text = text(builder.build(group("X", "51059", 1), DAY, 1));

        assertThat(text).startsWith("Exception Report").contains("Court Type: X");
        assertThat(logs.list).hasSize(1);
        ILoggingEvent event = logs.list.get(0);
        assertThat(event.getLevel().toString()).isEqualTo("WARN");
        assertThat(event.getFormattedMessage()).isEqualTo(
                "event=RPT_LAYOUT_DEFAULT reportType=EXCEPTION reportId=EXCEPTION-2026-11-21-X-51059"
                        + " courtTypeCode=X");
    }

    @Test
    void versionAppearsOnlyWhenRunSeqAboveOne() throws IOException {
        assertThat(text(builder.build(group("G", "51001", 1), DAY, 1))).doesNotContain("Version");
        assertThat(text(builder.build(group("G", "51001", 1), DAY, 2))).contains("Version: 2");
    }

    @Test
    void sectionHeadingsAndSummaryCountsArePresent() throws IOException {
        var sections = new LinkedHashMap<String, List<ReportableException>>();
        sections.put("18.2-266", rows("C", "51059", "18.2-266", 2));
        sections.put("46.2-301", rows("C", "51059", "46.2-301", 5));
        byte[] pdf = builder.build(new ReportGroup("C", "51059", sections), DAY, 1);
        writeSample("two-sections", pdf);
        String text = text(pdf);

        assertThat(text).contains("18.2-266 2", "46.2-301 5", "Open exceptions: 7")
                .contains("Code section: 18.2-266 (2)", "Code section: 46.2-301 (5)");
        assertThat(compact(text)).contains("CodesectionExceptions");
        assertThat(text.indexOf("Code section: 18.2-266 (2)")).isLessThan(text.indexOf("Code section: 46.2-301"));
        assertThat(text).contains("O-18.2-266-0", "CI-O-18.2-266-0", "Business rule failed for O-46.2-301-4",
                "corr-O-46.2-301-4");
    }

    @Test
    void labelWithApostrophePrintsUnchanged() throws IOException {
        var custom = new ExceptionReportPdfBuilder(properties(Map.of(
                "reporting.exception.labels.court-types.[G].title", "O'Brien's Court Report",
                "reporting.exception.labels.court-types.[G].section-heading", "Section {code}: {count} item's")),
                CLOCK);
        String text = text(custom.build(group("G", "51001", 2), DAY, 1));
        assertThat(text).contains("O'Brien's Court Report", "Section S-1: 2 item's");
    }

    @Test
    void largeTableRepeatsHeaderAndNumbersPages() throws IOException {
        byte[] pdf = builder.build(group("C", "51059", 2000), DAY, 1);
        PdfReader reader = new PdfReader(pdf);
        int pages = reader.getNumberOfPages();
        PdfTextExtractor extractor = new PdfTextExtractor(reader);

        assertThat(pages).isGreaterThan(2);
        String page2 = extractor.getTextFromPage(2);
        assertThat(compact(page2)).contains("OrderIDCaseItemIDSubsystemErrorCodeMessageCorrelationID")
                .contains("Page2of" + pages);
        assertThat(compact(extractor.getTextFromPage(pages))).contains("Page" + pages + "of" + pages);
    }

    @Test
    void tenThousandRowsStayUnderMaxMessageBytes() throws IOException {
        long start = System.nanoTime();
        byte[] pdf = builder.build(group("C", "51059", 10_000), DAY, 1);
        long ms = (System.nanoTime() - start) / 1_000_000;
        int pages = new PdfReader(pdf).getNumberOfPages();
        System.out.printf("10,000-row PDF: %,d bytes, %d pages, %d ms%n", pdf.length, pages, ms);
        assertThat(pdf.length).isLessThan(4_000_000);
    }

    private static ReportGroup group(String court, String fips, int count) {
        return new ReportGroup(court, fips, Map.of("S-1", rows(court, fips, "S-1", count)));
    }

    private static List<ReportableException> rows(String court, String fips, String section, int count) {
        var rows = new ArrayList<ReportableException>(count);
        for (int i = 0; i < count; i++) {
            rows.add(ExceptionTestFixtures.row(court, fips, section, "O-" + section + "-" + i));
        }
        return rows;
    }

    private static String text(byte[] pdf) throws IOException {
        PdfReader reader = new PdfReader(pdf);
        var extractor = new PdfTextExtractor(reader);
        var text = new StringBuilder();
        for (int page = 1; page <= reader.getNumberOfPages(); page++) {
            text.append(extractor.getTextFromPage(page)).append('\n');
        }
        return text.toString();
    }

    /** Table cells and the page-total template come out of the extractor without spaces; compare without them. */
    private static String compact(String text) {
        return text.replaceAll("\\s+", "");
    }

    private static void writeSample(String court, byte[] pdf) throws IOException {
        Path dir = Path.of("target", "sample-pdfs");
        Files.createDirectories(dir);
        Files.write(dir.resolve("exception-report-" + court + ".pdf"), pdf);
    }
}
