package com.acme.orchestration.reporting.exception;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** The exceptions of one Court Type Code + FIPS Code, by code section in report order. FR-4, FR-5 */
final class ReportGroup {

    private final String courtTypeCode;
    private final String fipsCode;
    private final Map<String, List<ReportableException>> sections;

    ReportGroup(String courtTypeCode, String fipsCode, Map<String, List<ReportableException>> sections) {
        this.courtTypeCode = Objects.requireNonNull(courtTypeCode, "courtTypeCode");
        this.fipsCode = Objects.requireNonNull(fipsCode, "fipsCode");
        Objects.requireNonNull(sections, "sections");
        var copy = new LinkedHashMap<String, List<ReportableException>>();
        sections.forEach((section, rows) -> copy.put(section, List.copyOf(rows)));
        this.sections = Collections.unmodifiableMap(copy);
    }

    String getCourtTypeCode() {
        return courtTypeCode;
    }

    String getFipsCode() {
        return fipsCode;
    }

    /** Code section to its rows, in report order. */
    Map<String, List<ReportableException>> getSections() {
        return sections;
    }

    int exceptionCount() {
        return sections.values().stream().mapToInt(List::size).sum();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ReportGroup)) {
            return false;
        }
        ReportGroup other = (ReportGroup) o;
        return courtTypeCode.equals(other.courtTypeCode) && fipsCode.equals(other.fipsCode)
                && sections.equals(other.sections);
    }

    @Override
    public int hashCode() {
        return Objects.hash(courtTypeCode, fipsCode, sections);
    }

    @Override
    public String toString() {
        return "ReportGroup{courtTypeCode=" + courtTypeCode + ", fipsCode=" + fipsCode + ", sections="
                + sections.keySet() + ", exceptionCount=" + exceptionCount() + "}";
    }
}
