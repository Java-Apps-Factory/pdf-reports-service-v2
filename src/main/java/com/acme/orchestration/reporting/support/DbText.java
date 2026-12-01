package com.acme.orchestration.reporting.support;

/** Cuts text to a DB2 column's UTF-8 byte length without splitting a character. NFR-8 */
public final class DbText {

    private DbText() {
    }

    /** Returns {@code value} unchanged if it fits in {@code maxBytes} UTF-8 bytes, else its longest prefix that fits. */
    public static String truncateUtf8(String value, int maxBytes) {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must be >= 0: " + maxBytes);
        }
        if (value == null) {
            return null;
        }
        // Each char contributes at most 3 bytes (a surrogate pair is 2 chars for 4 bytes), so this is a safe fast path.
        if ((long) value.length() * 3 <= maxBytes) {
            return value;
        }
        int bytes = 0;
        int i = 0;
        while (i < value.length()) {
            int codePoint = value.codePointAt(i);
            int size = utf8Length(codePoint);
            if (bytes + size > maxBytes) {
                return value.substring(0, i);
            }
            bytes += size;
            i += Character.charCount(codePoint);
        }
        return value;
    }

    private static int utf8Length(int codePoint) {
        if (codePoint < 0x80) {
            return 1;
        }
        if (codePoint < 0x800) {
            return 2;
        }
        if (codePoint < 0x10000) {
            // A lone surrogate is encoded by Java's UTF-8 encoder as '?' (1 byte); counting 3 stays on the safe side.
            return 3;
        }
        return 4;
    }
}
