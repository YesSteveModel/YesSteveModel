package com.elfmcys.ysm.diagnostics;

/** Bounded physical-line encoding for text supplied by business data or an exception. */
public final class TraceText {
    public static final int LINE_BYTES = 8192;

    private TraceText() {}

    /** Escapes a prefix without first copying or encoding the rest of the value. */
    public static String field(CharSequence value, int bytes) {
        var text = new StringBuilder(Math.min(bytes, value.length()));
        append(text, value, bytes);
        return text.toString();
    }

    static int append(StringBuilder text, CharSequence value, int budget) {
        int bytes = 0;
        for (int index = 0; index < value.length();) {
            int point = Character.codePointAt(value, index);
            String escape = switch (point) {
                case '\n' -> "\\n";
                case '\r' -> "\\r";
                case '\t' -> "\\t";
                case '\\' -> "\\\\";
                default -> null;
            };
            boolean unicodeEscape = escape == null && (Character.isISOControl(point) || point == 0x2028
                || point == 0x2029 || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE);
            int width = escape != null ? escape.length() : unicodeEscape ? 6 : utf8Width(point);
            if (width > budget - bytes) {
                if (bytes < budget) {
                    text.append('~');
                    bytes++;
                }
                break;
            }
            if (escape != null) {
                text.append(escape);
            } else if (unicodeEscape) {
                text.append("\\u");
                for (int shift = 12; shift >= 0; shift -= 4) {
                    text.append(Character.forDigit(point >>> shift & 15, 16));
                }
            } else {
                text.appendCodePoint(point);
            }
            bytes += width;
            index += Character.charCount(point);
        }
        return bytes;
    }

    // Bound each layer independently so a verbose wrapper cannot hide the underlying rejection.
    static void appendFailure(StringBuilder text, Throwable failure, int budget) {
        String previous = null;
        for (int depth = 0; failure != null && depth < 8 && budget > 3; depth++, failure = failure.getCause()) {
            var message = failure.getMessage();
            if (message == null || message.isBlank()) {
                if (failure.getCause() != null)
                    continue;
                message = failure.getClass().getSimpleName();
            }
            var cause = failure.getCause();
            if (message.equals(previous) || cause != null && message.startsWith(cause.getClass().getName()))
                continue;
            text.append(previous == null ? " " : " / ");
            budget -= previous == null ? 1 : 3;
            budget -= append(text, message, failure.getCause() == null ? budget : Math.min(budget / 2, 768));
            previous = message;
        }
    }

    static int utf8Bytes(CharSequence text) {
        int bytes = 0;
        for (int index = 0; index < text.length();) {
            int point = Character.codePointAt(text, index);
            bytes += utf8Width(point);
            index += Character.charCount(point);
        }
        return bytes;
    }

    private static int utf8Width(int point) {
        if (point < 0x80)
            return 1;
        if (point < 0x800)
            return 2;
        return point < 0x10000 ? 3 : 4;
    }
}
