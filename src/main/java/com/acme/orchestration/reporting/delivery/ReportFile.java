package com.acme.orchestration.reporting.delivery;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** One file of a run: a group key, its group attributes, its item count and a lazy PDF renderer. FR-4, FR-6, FR-15 */
public final class ReportFile {

    private static final Pattern GROUP_KEY = Pattern.compile("[A-Za-z0-9_.-]{1,50}");

    /** Generic JMS properties of the report message (design §7.2); group attributes must not reuse them. */
    private static final Set<String> GENERIC_PROPERTIES = Set.of("reportType", "reportId", "reportVersion",
            "reportDate", "groupKey", "itemCount", "attemptNo", "sha256", "contentType", "schemaVersion");

    /** Words the JMS selector grammar reserves; they are not valid property names. */
    private static final Set<String> JMS_RESERVED = Set.of("NULL", "TRUE", "FALSE", "NOT", "AND", "OR", "BETWEEN",
            "LIKE", "IN", "IS", "ESCAPE");

    private final String groupKey;
    private final Map<String, String> groupAttributes;
    private final int itemCount;
    private final Supplier<byte[]> renderer;

    public ReportFile(String groupKey, Map<String, String> groupAttributes, int itemCount,
            Supplier<byte[]> renderer) {
        Objects.requireNonNull(groupKey, "groupKey");
        Objects.requireNonNull(groupAttributes, "groupAttributes");
        Objects.requireNonNull(renderer, "renderer");
        if (!GROUP_KEY.matcher(groupKey).matches()) {
            throw new IllegalArgumentException("groupKey must match " + GROUP_KEY + ": " + groupKey);
        }
        groupAttributes.forEach(ReportFile::validateAttribute);
        this.groupKey = groupKey;
        this.groupAttributes = Collections.unmodifiableMap(new LinkedHashMap<>(groupAttributes));
        this.itemCount = itemCount;
        this.renderer = renderer;
    }

    private static void validateAttribute(String key, String value) {
        if (!isJmsPropertyName(key)) {
            throw new IllegalArgumentException("group attribute key is not a valid JMS property name: " + key);
        }
        if (GENERIC_PROPERTIES.contains(key)) {
            throw new IllegalArgumentException("group attribute key collides with a generic JMS property: " + key);
        }
        if (value == null || value.indexOf(';') >= 0 || value.indexOf('=') >= 0) {
            throw new IllegalArgumentException(
                    "group attribute value must be non-null without ';' or '=': " + key + "=" + value);
        }
    }

    private static boolean isJmsPropertyName(String key) {
        if (key == null || key.isEmpty() || !Character.isJavaIdentifierStart(key.charAt(0))) {
            return false;
        }
        for (int i = 1; i < key.length(); i++) {
            if (!Character.isJavaIdentifierPart(key.charAt(i))) {
                return false;
            }
        }
        return !key.startsWith("JMS") && !JMS_RESERVED.contains(key.toUpperCase(Locale.ROOT));
    }

    public String getGroupKey() {
        return groupKey;
    }

    /** Group attributes in the order the report defined them. */
    public Map<String, String> getGroupAttributes() {
        return groupAttributes;
    }

    public int getItemCount() {
        return itemCount;
    }

    /** Renders the PDF now by calling the renderer. */
    public byte[] render() {
        return renderer.get();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ReportFile)) {
            return false;
        }
        ReportFile other = (ReportFile) o;
        return itemCount == other.itemCount && groupKey.equals(other.groupKey)
                && groupAttributes.equals(other.groupAttributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(groupKey, groupAttributes, itemCount);
    }

    @Override
    public String toString() {
        return "ReportFile{groupKey=" + groupKey + ", groupAttributes=" + groupAttributes + ", itemCount="
                + itemCount + "}";
    }
}
