package com.acme.orchestration.reporting.exception;

import static com.acme.orchestration.reporting.exception.ExceptionTestFixtures.properties;
import static com.acme.orchestration.reporting.exception.ExceptionTestFixtures.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ExceptionGrouperTest {

    private final ExceptionGrouper grouper = new ExceptionGrouper(properties());

    @Test
    void emptyInputGivesNoGroups() {
        assertThat(grouper.group(List.of())).isEmpty();
    }

    @Test
    void oneGroupPerCourtTypeAndFipsSortedByCourtTypeThenFips() {
        List<ReportGroup> groups = grouper.group(List.of(
                row("J", "51001", "S", "1"),
                row("C", "51059", "S", "2"),
                row("G", "51001", "S", "3"),
                row("C", "51003", "S", "4"),
                row("C", "51059", "S", "5"),
                row("G", "51001", "T", "6")));

        assertThat(groups).extracting(g -> g.getCourtTypeCode() + "-" + g.getFipsCode())
                .containsExactly("C-51003", "C-51059", "G-51001", "J-51001");
        assertThat(groups).extracting(ReportGroup::exceptionCount).containsExactly(1, 2, 2, 1);
    }

    @Test
    void sevenCombinationsGiveSevenGroups() {
        List<ReportableException> rows = List.of(row("G", "1", "S", "a"), row("G", "2", "S", "b"),
                row("J", "1", "S", "c"), row("J", "2", "S", "d"), row("C", "1", "S", "e"), row("C", "2", "S", "f"),
                row("C", "3", "S", "g"), row("C", "3", "S", "h"));
        assertThat(grouper.group(rows)).hasSize(7);
    }

    @Test
    void sectionsFollowConfiguredOrderThenAlphabetical() {
        var ordered = new ExceptionGrouper(properties(Map.of(
                "reporting.exception.code-section-order", "18.2-266,46.2-301")));

        ReportGroup group = ordered.group(List.of(
                row("C", "51059", "Z-9", "1"),
                row("C", "51059", "46.2-301", "2"),
                row("C", "51059", "A-1", "3"),
                row("C", "51059", "18.2-266", "4"),
                row("C", "51059", "M-5", "5"))).get(0);

        assertThat(group.getSections().keySet()).containsExactly("18.2-266", "46.2-301", "A-1", "M-5", "Z-9");
    }

    @Test
    void configuredSectionsMissingFromTheDataAreSkipped() {
        var ordered = new ExceptionGrouper(properties(Map.of("reporting.exception.code-section-order", "X,B")));
        ReportGroup group = ordered.group(List.of(row("C", "1", "B", "1"), row("C", "1", "A", "2"))).get(0);
        assertThat(group.getSections().keySet()).containsExactly("B", "A");
    }

    @Test
    void rowOrderIsPreservedWithinSections() {
        ReportGroup group = grouper.group(List.of(
                row("C", "1", "S", "03"),
                row("C", "1", "T", "99"),
                row("C", "1", "S", "01"),
                row("C", "1", "S", "02"))).get(0);

        assertThat(group.getSections().get("S")).extracting(ReportableException::getOrderId)
                .containsExactly("03", "01", "02");
    }

    @Test
    void returnedCollectionsAreUnmodifiable() {
        List<ReportGroup> groups = grouper.group(List.of(row("C", "1", "S", "1")));
        ReportGroup group = groups.get(0);

        assertThatThrownBy(() -> groups.add(group)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> group.getSections().put("X", List.of()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> group.getSections().get("S").add(row("C", "1", "S", "2")))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
