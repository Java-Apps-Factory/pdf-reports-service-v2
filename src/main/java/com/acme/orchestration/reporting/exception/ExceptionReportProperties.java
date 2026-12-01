package com.acme.orchestration.reporting.exception;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.validation.Valid;
import javax.validation.constraints.AssertTrue;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotEmpty;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Exception report settings: resolution sync, code section order and wording per court type. FR-3, FR-5, FR-14, NFR-10 */
@Validated
@ConstructorBinding
@ConfigurationProperties("reporting.exception")
public class ExceptionReportProperties {

    @NotNull
    @Valid
    private final Resolution resolution;

    @NotNull
    private final List<String> codeSectionOrder;

    @NotNull
    @Valid
    private final LabelSettings labels;

    private final Map<String, Labels> mergedCourtTypeLabels;

    public ExceptionReportProperties(Resolution resolution, @DefaultValue List<String> codeSectionOrder,
            LabelSettings labels) {
        this.resolution = resolution;
        this.codeSectionOrder = codeSectionOrder == null ? null : List.copyOf(codeSectionOrder);
        this.labels = labels;
        this.mergedCourtTypeLabels = mergeCourtTypeLabels(labels);
    }

    public Resolution getResolution() {
        return resolution;
    }

    public List<String> getCodeSectionOrder() {
        return codeSectionOrder;
    }

    public LabelSettings getLabels() {
        return labels;
    }

    /** Returns the merged labels of a configured court type, or the default labels for any other court type. */
    public Labels labelsFor(String courtTypeCode) {
        Labels own = mergedCourtTypeLabels.get(courtTypeCode);
        return own != null ? own : labels.getDefaultLabels();
    }

    /** Tells whether the court type has its own labels configured under {@code labels.court-types}. */
    public boolean hasLabels(String courtTypeCode) {
        return mergedCourtTypeLabels.containsKey(courtTypeCode);
    }

    private static Map<String, Labels> mergeCourtTypeLabels(LabelSettings settings) {
        if (settings == null || settings.getDefaultLabels() == null) {
            return Map.of(); // validation reports the missing defaults
        }
        var merged = new LinkedHashMap<String, Labels>();
        settings.getCourtTypes().forEach((code, own) -> merged.put(code, merge(own, settings.getDefaultLabels())));
        return Collections.unmodifiableMap(merged);
    }

    private static Labels merge(Labels own, Labels defaults) {
        if (own == null) {
            return defaults;
        }
        return new Labels(firstNonNull(own.title, defaults.title),
                firstNonNull(own.courtType, defaults.courtType),
                firstNonNull(own.fips, defaults.fips),
                firstNonNull(own.reportDate, defaults.reportDate),
                firstNonNull(own.version, defaults.version),
                firstNonNull(own.total, defaults.total),
                firstNonNull(own.summarySection, defaults.summarySection),
                firstNonNull(own.summaryCount, defaults.summaryCount),
                firstNonNull(own.sectionHeading, defaults.sectionHeading),
                firstNonNull(own.orderId, defaults.orderId),
                firstNonNull(own.caseItemId, defaults.caseItemId),
                firstNonNull(own.subsystem, defaults.subsystem),
                firstNonNull(own.errorCode, defaults.errorCode),
                firstNonNull(own.message, defaults.message),
                firstNonNull(own.correlationId, defaults.correlationId),
                firstNonNull(own.page, defaults.page),
                firstNonNull(own.generated, defaults.generated));
    }

    private static String firstNonNull(String value, String fallback) {
        return value != null ? value : fallback;
    }

    /** Resolution sync guard settings for the prepare step. FR-3 */
    public static class Resolution {

        @NotNull
        @Pattern(regexp = "[A-Z0-9_]+\\.[A-Z0-9_]+")
        private final String caseItemTable;

        @NotEmpty
        private final List<String> resolvedCaseItemStatuses;

        @NotNull
        private final Duration settleWindow;

        @Min(1)
        private final int chunkSize;

        public Resolution(String caseItemTable, @DefaultValue("COMPLETED") List<String> resolvedCaseItemStatuses,
                @DefaultValue("15m") Duration settleWindow, @DefaultValue("500") int chunkSize) {
            this.caseItemTable = caseItemTable;
            this.resolvedCaseItemStatuses =
                    resolvedCaseItemStatuses == null ? null : List.copyOf(resolvedCaseItemStatuses);
            this.settleWindow = settleWindow;
            this.chunkSize = chunkSize;
        }

        public String getCaseItemTable() {
            return caseItemTable;
        }

        public List<String> getResolvedCaseItemStatuses() {
            return resolvedCaseItemStatuses;
        }

        public Duration getSettleWindow() {
            return settleWindow;
        }

        public int getChunkSize() {
            return chunkSize;
        }
    }

    /** Default labels plus the labels each court type overrides. FR-14 */
    public static class LabelSettings {

        @NotNull
        private final Labels defaultLabels;

        private final Map<String, Labels> courtTypes;

        public LabelSettings(Labels defaultLabels, @DefaultValue Map<String, Labels> courtTypes) {
            this.defaultLabels = defaultLabels;
            this.courtTypes = courtTypes == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(courtTypes));
        }

        public Labels getDefaultLabels() {
            return defaultLabels;
        }

        /**
         * Requires every default label to be non-blank. Not {@code @NotBlank} on {@link Labels} fields: Boot validates
         * every bound object, so that would also reject the court types, which hold only the labels that differ.
         */
        @AssertTrue(message = "every default label must be non-blank")
        public boolean isDefaultLabelsComplete() {
            return defaultLabels == null || defaultLabels.blankLabels().isEmpty();
        }

        public Map<String, Labels> getCourtTypes() {
            return courtTypes;
        }
    }

    /** Every text printed on an exception report PDF; null fields of a court type fall back to the defaults. FR-5, FR-14 */
    public static class Labels {

        private final String title;

        private final String courtType;

        private final String fips;

        private final String reportDate;

        private final String version;

        private final String total;

        private final String summarySection;

        private final String summaryCount;

        private final String sectionHeading;

        private final String orderId;

        private final String caseItemId;

        private final String subsystem;

        private final String errorCode;

        private final String message;

        private final String correlationId;

        private final String page;

        private final String generated;

        public Labels(String title,
                String courtType,
                String fips,
                String reportDate,
                String version,
                String total,
                String summarySection,
                String summaryCount,
                String sectionHeading,
                String orderId,
                String caseItemId,
                String subsystem,
                String errorCode,
                String message,
                String correlationId,
                String page,
                String generated) {
            this.title = title;
            this.courtType = courtType;
            this.fips = fips;
            this.reportDate = reportDate;
            this.version = version;
            this.total = total;
            this.summarySection = summarySection;
            this.summaryCount = summaryCount;
            this.sectionHeading = sectionHeading;
            this.orderId = orderId;
            this.caseItemId = caseItemId;
            this.subsystem = subsystem;
            this.errorCode = errorCode;
            this.message = message;
            this.correlationId = correlationId;
            this.page = page;
            this.generated = generated;
        }

        public String getTitle() {
            return title;
        }

        public String getCourtType() {
            return courtType;
        }

        public String getFips() {
            return fips;
        }

        public String getReportDate() {
            return reportDate;
        }

        public String getVersion() {
            return version;
        }

        public String getTotal() {
            return total;
        }

        public String getSummarySection() {
            return summarySection;
        }

        public String getSummaryCount() {
            return summaryCount;
        }

        public String getSectionHeading() {
            return sectionHeading;
        }

        public String getOrderId() {
            return orderId;
        }

        public String getCaseItemId() {
            return caseItemId;
        }

        public String getSubsystem() {
            return subsystem;
        }

        public String getErrorCode() {
            return errorCode;
        }

        public String getMessage() {
            return message;
        }

        public String getCorrelationId() {
            return correlationId;
        }

        public String getPage() {
            return page;
        }

        public String getGenerated() {
            return generated;
        }
    
        List<String> blankLabels() {
            var blank = new ArrayList<String>();
            addIfBlank(blank, "title", title);
            addIfBlank(blank, "court-type", courtType);
            addIfBlank(blank, "fips", fips);
            addIfBlank(blank, "report-date", reportDate);
            addIfBlank(blank, "version", version);
            addIfBlank(blank, "total", total);
            addIfBlank(blank, "summary-section", summarySection);
            addIfBlank(blank, "summary-count", summaryCount);
            addIfBlank(blank, "section-heading", sectionHeading);
            addIfBlank(blank, "order-id", orderId);
            addIfBlank(blank, "case-item-id", caseItemId);
            addIfBlank(blank, "subsystem", subsystem);
            addIfBlank(blank, "error-code", errorCode);
            addIfBlank(blank, "message", message);
            addIfBlank(blank, "correlation-id", correlationId);
            addIfBlank(blank, "page", page);
            addIfBlank(blank, "generated", generated);
            return blank;
        }

        private static void addIfBlank(List<String> blank, String key, String value) {
            if (value == null || value.isBlank()) {
                blank.add(key);
            }
        }
    }
}
