package com.acme.orchestration.reporting.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class DbTextTest {

    private static final String EMOJI = "😀"; // 😀, 4 bytes in UTF-8

    @Test
    void nullStaysNull() {
        assertThat(DbText.truncateUtf8(null, 10)).isNull();
    }

    @Test
    void asciiUnderAndAtLimitIsUnchanged() {
        assertThat(DbText.truncateUtf8("abc", 10)).isEqualTo("abc");
        assertThat(DbText.truncateUtf8("abcdefghij", 10)).isEqualTo("abcdefghij");
        assertThat(DbText.truncateUtf8("", 0)).isEqualTo("");
    }

    @Test
    void asciiOverLimitIsCut() {
        assertThat(DbText.truncateUtf8("abcdefghijk", 10)).isEqualTo("abcdefghij");
        assertThat(DbText.truncateUtf8("abc", 0)).isEqualTo("");
    }

    @Test
    void twoByteCharacterIsNeverSplit() {
        // "aé" = 1 + 2 bytes
        assertThat(DbText.truncateUtf8("aé", 2)).isEqualTo("a");
        assertThat(DbText.truncateUtf8("aé", 3)).isEqualTo("aé");
        assertThat(DbText.truncateUtf8("éééé", 7)).isEqualTo("ééé");
    }

    @Test
    void threeByteCharacterIsNeverSplit() {
        assertThat(DbText.truncateUtf8("a汉", 3)).isEqualTo("a");
        assertThat(DbText.truncateUtf8("a汉", 4)).isEqualTo("a汉");
        assertThat(DbText.truncateUtf8("汉汉汉", 8)).isEqualTo("汉汉");
    }

    @Test
    void fourByteEmojiIsNeverSplit() {
        String value = "a" + EMOJI + "b";
        assertThat(DbText.truncateUtf8(value, 1)).isEqualTo("a");
        assertThat(DbText.truncateUtf8(value, 4)).isEqualTo("a");
        assertThat(DbText.truncateUtf8(value, 5)).isEqualTo("a" + EMOJI);
        assertThat(DbText.truncateUtf8(value, 6)).isEqualTo(value);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 13, 17, 25, 100})
    void resultNeverExceedsMaxBytes(int maxBytes) {
        String mixed = "aé汉" + EMOJI + "zé汉" + EMOJI + "汉é";
        String result = DbText.truncateUtf8(mixed, maxBytes);
        assertThat(result.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(maxBytes);
        assertThat(mixed).startsWith(result);
        // the cut is at a code point boundary: re-encoding round-trips
        assertThat(new String(result.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)).isEqualTo(result);
    }

    @Test
    void longestFittingPrefixIsKept() {
        String mixed = "aé汉" + EMOJI; // 1 + 2 + 3 + 4 = 10 bytes
        assertThat(DbText.truncateUtf8(mixed, 9)).isEqualTo("aé汉");
        assertThat(DbText.truncateUtf8(mixed, 6)).isEqualTo("aé汉");
        assertThat(DbText.truncateUtf8(mixed, 5)).isEqualTo("aé");
    }

    @Test
    void negativeMaxBytesIsRejected() {
        assertThatThrownBy(() -> DbText.truncateUtf8("a", -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
