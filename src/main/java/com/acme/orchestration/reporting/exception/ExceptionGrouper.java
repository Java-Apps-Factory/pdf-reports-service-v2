package com.acme.orchestration.reporting.exception;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Groups reportable exceptions by Court Type Code + FIPS Code and orders their code sections. FR-4, FR-5 */
@Component
class ExceptionGrouper {

    private static final Comparator<ReportGroup> GROUP_ORDER = Comparator.comparing(ReportGroup::getCourtTypeCode)
            .thenComparing(ReportGroup::getFipsCode);

    private final List<String> codeSectionOrder;

    ExceptionGrouper(ExceptionReportProperties properties) {
        this.codeSectionOrder = properties.getCodeSectionOrder();
    }

    /**
     * Returns one group per court type + FIPS, sorted by court type then FIPS. Sections follow
     * {@code code-section-order}, then the rest alphabetically; rows keep their input order.
     */
    List<ReportGroup> group(List<ReportableException> rows) {
        var byGroup = new LinkedHashMap<List<String>, Map<String, List<ReportableException>>>();
        for (ReportableException row : rows) {
            byGroup.computeIfAbsent(List.of(row.getCourtTypeCode(), row.getFipsCode()), k -> new LinkedHashMap<>())
                    .computeIfAbsent(row.getCodeSection(), s -> new ArrayList<>())
                    .add(row);
        }
        var groups = new ArrayList<ReportGroup>(byGroup.size());
        byGroup.forEach((key, sections) ->
                groups.add(new ReportGroup(key.get(0), key.get(1), orderSections(sections))));
        groups.sort(GROUP_ORDER);
        return List.copyOf(groups);
    }

    private Map<String, List<ReportableException>> orderSections(Map<String, List<ReportableException>> sections) {
        var ordered = new LinkedHashMap<String, List<ReportableException>>();
        for (String section : codeSectionOrder) {
            if (sections.containsKey(section)) {
                ordered.put(section, sections.get(section));
            }
        }
        sections.keySet().stream()
                .filter(section -> !ordered.containsKey(section))
                .sorted()
                .forEach(section -> ordered.put(section, sections.get(section)));
        return ordered;
    }
}
