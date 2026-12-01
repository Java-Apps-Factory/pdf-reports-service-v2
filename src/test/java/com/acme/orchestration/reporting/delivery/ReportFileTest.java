package com.acme.orchestration.reporting.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReportFileTest {

    private static final byte[] PDF = {'%', 'P', 'D', 'F'};

    @ParameterizedTest
    @ValueSource(strings = {"", "C 51059", "C/51059", "C-51059!", "é",
        "123456789012345678901234567890123456789012345678901"})
    void rejectsBadGroupKey(String groupKey) {
        assertThatThrownBy(() -> new ReportFile(groupKey, Map.of(), 1, () -> PDF))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("groupKey");
    }

    @ParameterizedTest
    @ValueSource(strings = {"C-51059", "a_b.c-d", "12345678901234567890123456789012345678901234567890"})
    void acceptsGoodGroupKey(String groupKey) {
        assertThat(new ReportFile(groupKey, Map.of(), 1, () -> PDF).getGroupKey()).isEqualTo(groupKey);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1abc", "court-type", "court type", "JMSXGroupID", "JMSType", "AND", "null"})
    void rejectsKeyThatIsNotAJmsPropertyName(String key) {
        assertThatThrownBy(() -> new ReportFile("G-1", Map.of(key, "v"), 1, () -> PDF))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not a valid JMS property name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"reportType", "reportId", "reportVersion", "reportDate", "groupKey", "itemCount",
        "attemptNo", "sha256", "contentType", "schemaVersion"})
    void rejectsKeyCollidingWithGenericProperty(String key) {
        assertThatThrownBy(() -> new ReportFile("G-1", Map.of(key, "v"), 1, () -> PDF))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("collides");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a;b", "a=b", ";", "="})
    void rejectsValueWithSeparator(String value) {
        assertThatThrownBy(() -> new ReportFile("G-1", Map.of("courtTypeCode", value), 1, () -> PDF))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("';' or '='");
    }

    @Test
    void rejectsNullValue() {
        var attrs = new LinkedHashMap<String, String>();
        attrs.put("courtTypeCode", null);
        assertThatThrownBy(() -> new ReportFile("G-1", attrs, 1, () -> PDF))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNullRequiredFields() {
        assertThatThrownBy(() -> new ReportFile(null, Map.of(), 1, () -> PDF)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ReportFile("G-1", null, 1, () -> PDF)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ReportFile("G-1", Map.of(), 1, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void keepsAttributeOrderAndIsUnmodifiable() {
        var attrs = new LinkedHashMap<String, String>();
        attrs.put("zeta", "1");
        attrs.put("alpha", "2");
        attrs.put("fipsCode", "51059");
        attrs.put("courtTypeCode", "C");
        var file = new ReportFile("C-51059", attrs, 3, () -> PDF);
        attrs.put("late", "x");

        assertThat(file.getGroupAttributes()).containsExactly(Map.entry("zeta", "1"), Map.entry("alpha", "2"),
                Map.entry("fipsCode", "51059"), Map.entry("courtTypeCode", "C"));
        assertThatThrownBy(() -> file.getGroupAttributes().put("x", "y"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void renderCallsSupplierOnlyWhenInvoked() {
        var calls = new AtomicInteger();
        var file = new ReportFile("G-1", Map.of(), 1, () -> {
            calls.incrementAndGet();
            return PDF;
        });
        assertThat(calls).hasValue(0);
        file.toString();
        file.hashCode();
        file.equals(file);
        assertThat(calls).hasValue(0);
        assertThat(file.render()).isEqualTo(PDF);
        assertThat(calls).hasValue(1);
    }

    @Test
    void equalityIgnoresRenderer() {
        var a = new ReportFile("G-1", Map.of("courtTypeCode", "G"), 2, () -> PDF);
        var b = new ReportFile("G-1", Map.of("courtTypeCode", "G"), 2, () -> new byte[0]);
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(new ReportFile("G-1", Map.of("courtTypeCode", "G"), 3, () -> PDF));
        assertThat(a.toString()).contains("G-1", "courtTypeCode=G", "itemCount=2").doesNotContain("renderer");
    }
}
