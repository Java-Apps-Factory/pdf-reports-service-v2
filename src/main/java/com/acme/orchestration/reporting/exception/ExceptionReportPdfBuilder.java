package com.acme.orchestration.reporting.exception;

import com.acme.orchestration.reporting.exception.ExceptionReportProperties.Labels;
import com.acme.orchestration.reporting.support.LogEvents;
import com.lowagie.text.Document;
import com.lowagie.text.DocumentException;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfContentByte;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfPageEventHelper;
import com.lowagie.text.pdf.PdfTemplate;
import com.lowagie.text.pdf.PdfWriter;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/** Builds the exception report PDF of one court type + FIPS group, worded per court type. FR-5, FR-14 */
@Component
class ExceptionReportPdfBuilder {

    private static final Logger log = LoggerFactory.getLogger(ExceptionReportPdfBuilder.class);

    static final String REPORT_TYPE = "EXCEPTION";

    private static final Font TITLE_FONT = FontFactory.getFont(FontFactory.HELVETICA, 12, Font.BOLD);
    private static final Font BODY_FONT = FontFactory.getFont(FontFactory.HELVETICA, 9);
    private static final Font CELL_FONT = FontFactory.getFont(FontFactory.HELVETICA, 8);
    private static final Font CORRELATION_FONT = FontFactory.getFont(FontFactory.HELVETICA, 7);

    private static final float[] COLUMN_WIDTHS = {14, 14, 12, 12, 34, 14};
    private static final int FLUSH_EVERY_ROWS = 500;
    private static final Color HEADER_BACKGROUND = new Color(230, 230, 230);
    private static final DateTimeFormatter GENERATED_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z");

    private final ExceptionReportProperties properties;
    private final Clock clock;

    ExceptionReportPdfBuilder(ExceptionReportProperties properties, @Qualifier("reportingClock") Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /** Renders the group as an A4 landscape PDF; a new Document per call keeps the builder thread-safe. */
    byte[] build(ReportGroup group, LocalDate reportDate, int runSeq) {
        String courtTypeCode = group.getCourtTypeCode();
        String reportId = REPORT_TYPE + "-" + reportDate + "-" + courtTypeCode + "-" + group.getFipsCode();
        if (!properties.hasLabels(courtTypeCode)) {
            log.warn("event={} reportType={} reportId={} courtTypeCode={}", LogEvents.RPT_LAYOUT_DEFAULT,
                    REPORT_TYPE, reportId, courtTypeCode);
        }
        Labels labels = properties.labelsFor(courtTypeCode);
        String generated = labels.getGenerated() + " " + ZonedDateTime.now(clock).format(GENERATED_FORMAT);

        var out = new ByteArrayOutputStream();
        var document = new Document(PageSize.A4.rotate(), 36, 36, 54, 54);
        try {
            PdfWriter writer = PdfWriter.getInstance(document, out);
            writer.setPageEvent(new PageFooter(labels.getPage(), generated));
            document.addTitle(reportId);
            document.addSubject(reportId);
            document.open();
            addHeader(document, group, labels, reportDate, runSeq);
            addSummary(document, group, labels);
            for (Map.Entry<String, List<ReportableException>> section : group.getSections().entrySet()) {
                addSection(document, labels, section.getKey(), section.getValue());
            }
        } catch (DocumentException e) {
            throw new IllegalStateException("PDF build failed for " + reportId, e);
        } finally {
            if (document.isOpen()) {
                document.close();
            }
        }
        return out.toByteArray();
    }

    private static void addHeader(Document document, ReportGroup group, Labels labels, LocalDate reportDate,
            int runSeq) throws DocumentException {
        document.add(new Paragraph(labels.getTitle(), TITLE_FONT));
        document.add(new Paragraph(labels.getCourtType() + ": " + group.getCourtTypeCode() + "   "
                + labels.getFips() + ": " + group.getFipsCode() + "   "
                + labels.getReportDate() + ": " + reportDate, BODY_FONT));
        if (runSeq > 1) {
            document.add(new Paragraph(labels.getVersion() + ": " + runSeq, BODY_FONT));
        }
        var total = new Paragraph(labels.getTotal() + ": " + group.exceptionCount(), BODY_FONT);
        total.setSpacingAfter(8);
        document.add(total);
    }

    private static void addSummary(Document document, ReportGroup group, Labels labels) throws DocumentException {
        var table = new PdfPTable(new float[] {3, 1});
        table.setWidthPercentage(40);
        table.setHorizontalAlignment(Element.ALIGN_LEFT);
        table.setHeaderRows(1);
        table.setSpacingAfter(10);
        table.addCell(headerCell(labels.getSummarySection()));
        table.addCell(headerCell(labels.getSummaryCount()));
        group.getSections().forEach((section, rows) -> {
            table.addCell(cell(section, CELL_FONT));
            PdfPCell count = cell(Integer.toString(rows.size()), CELL_FONT);
            count.setHorizontalAlignment(Element.ALIGN_RIGHT);
            table.addCell(count);
        });
        document.add(table);
    }

    private static void addSection(Document document, Labels labels, String section,
            List<ReportableException> rows) throws DocumentException {
        String heading = labels.getSectionHeading()
                .replace("{code}", section)
                .replace("{count}", Integer.toString(rows.size()));
        var headingParagraph = new Paragraph(heading, BODY_FONT);
        headingParagraph.setSpacingBefore(6);
        headingParagraph.setSpacingAfter(4);
        document.add(headingParagraph);

        var table = new PdfPTable(COLUMN_WIDTHS);
        table.setWidthPercentage(100);
        table.setHeaderRows(1);
        table.setSplitLate(false);
        table.setComplete(false);
        for (String header : List.of(labels.getOrderId(), labels.getCaseItemId(), labels.getSubsystem(),
                labels.getErrorCode(), labels.getMessage(), labels.getCorrelationId())) {
            table.addCell(headerCell(header));
        }
        int added = 0;
        for (ReportableException row : rows) {
            table.addCell(cell(row.getOrderId(), CELL_FONT));
            table.addCell(cell(row.getCaseItemId(), CELL_FONT));
            table.addCell(cell(row.getSubsystemCode(), CELL_FONT));
            table.addCell(cell(row.getErrorCode(), CELL_FONT));
            table.addCell(cell(row.getErrorMessage(), CELL_FONT));
            table.addCell(cell(row.getCorrelationId(), CORRELATION_FONT));
            added++;
            if (added % FLUSH_EVERY_ROWS == 0) {
                document.add(table);
            }
        }
        table.setComplete(true);
        document.add(table);
    }

    private static PdfPCell headerCell(String text) {
        PdfPCell cell = cell(text, CELL_FONT);
        cell.setBackgroundColor(HEADER_BACKGROUND);
        return cell;
    }

    private static PdfPCell cell(String text, Font font) {
        var cell = new PdfPCell(new Phrase(text == null ? "" : text, font));
        cell.setPadding(3);
        return cell;
    }

    /** Writes "Page X of Y" and the generation time on every page; Y is filled into a template on close. FR-5 */
    private static final class PageFooter extends PdfPageEventHelper {

        private static final float FONT_SIZE = 8;

        private final String pagePrefix;
        private final String pageSuffix;
        private final String generated;
        private final BaseFont baseFont;
        private PdfTemplate totalPages;

        PageFooter(String pageLabel, String generated) {
            int pagesAt = pageLabel.indexOf("{pages}");
            this.pagePrefix = pagesAt < 0 ? pageLabel : pageLabel.substring(0, pagesAt);
            this.pageSuffix = pagesAt < 0 ? null : pageLabel.substring(pagesAt + "{pages}".length());
            this.generated = generated;
            this.baseFont = BODY_FONT.getCalculatedBaseFont(false);
        }

        @Override
        public void onOpenDocument(PdfWriter writer, Document document) {
            if (pageSuffix != null) {
                totalPages = writer.getDirectContent().createTemplate(100, FONT_SIZE + 4);
            }
        }

        @Override
        public void onEndPage(PdfWriter writer, Document document) {
            PdfContentByte canvas = writer.getDirectContent();
            float y = document.bottom() - 24;
            String prefix = pagePrefix.replace("{page}", Integer.toString(writer.getPageNumber()));
            canvas.beginText();
            canvas.setFontAndSize(baseFont, FONT_SIZE);
            canvas.setTextMatrix(document.left(), y);
            canvas.showText(prefix);
            canvas.endText();
            if (totalPages != null) {
                canvas.addTemplate(totalPages, document.left() + baseFont.getWidthPoint(prefix, FONT_SIZE), y);
            }
            canvas.beginText();
            canvas.setFontAndSize(baseFont, FONT_SIZE);
            canvas.showTextAligned(Element.ALIGN_RIGHT, generated, document.right(), y, 0);
            canvas.endText();
        }

        @Override
        public void onCloseDocument(PdfWriter writer, Document document) {
            if (totalPages != null) {
                totalPages.beginText();
                totalPages.setFontAndSize(baseFont, FONT_SIZE);
                totalPages.setTextMatrix(0, 0);
                totalPages.showText((writer.getPageNumber() - 1) + pageSuffix);
                totalPages.endText();
            }
        }
    }
}
