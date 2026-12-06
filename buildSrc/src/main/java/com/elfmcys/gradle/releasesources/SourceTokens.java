package com.elfmcys.gradle.releasesources;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Locates spelling in compiler-owned name ranges. Matching uses translated characters, while edits use raw UTF-16
 * offsets.
 */
final class SourceTokens {
    private final String raw;
    private final String translated;
    private final int[] rawOffsets;
    private final List<Token> javaTokens = new ArrayList<>();
    private final List<DocComment> docComments = new ArrayList<>();
    private final Map<Integer, List<DocGap>> gapsByToken = new HashMap<>();
    private boolean scanned;

    SourceTokens(String raw) {
        this.raw = raw;
        if (raw.indexOf("\\u") < 0) {
            translated = raw;
            rawOffsets = null;
        } else {
            rawOffsets = new int[raw.length() + 1];
            translated = translate(raw, rawOffsets);
        }
    }

    List<Token> tokens(int start, int end, boolean documentation) {
        if (start < 0 || start >= end || end > rawOffset(translated.length())) {
            return List.of();
        }
        if (!scanned) {
            scanJava();
            scanned = true;
        }
        if (documentation) {
            return docTokens(start, end);
        }
        int first = firstEndingAfter(javaTokens, start);
        int last = firstEndingAfter(javaTokens, end);
        if (first < last && javaTokens.get(first).start() < start) {
            first++;
        }
        return javaTokens.subList(first, last);
    }

    int docEnd(int position) {
        if (position <= 0 || position >= rawOffset(translated.length())) {
            return position;
        }
        int offset = translatedOffset(position);
        if (offset >= 0) {
            return position;
        }
        // At the very end of a comment, DocTrees can extrapolate the end into the final escape.
        int end = -offset - 1;
        if (end < translated.length()
            && Character.isSurrogatePair(translated.charAt(end - 1), translated.charAt(end))) {
            end++;
        }
        return rawOffset(end);
    }

    String replacement(Token token, String spelling) {
        List<DocGap> gaps = gapsByToken.get(token.start());
        if (gaps == null) {
            return spelling;
        }
        var result = new StringBuilder();
        int copied = 0;
        for (DocGap gap : gaps) {
            int split = Math.min(gap.spellingOffset(), spelling.length());
            if (split > 0 && split < spelling.length()
                && Character.isSurrogatePair(spelling.charAt(split - 1), spelling.charAt(split))) {
                split--;
            }
            result.append(spelling, copied, split).append(raw, gap.start(), gap.end());
            copied = split;
        }
        return result.append(spelling, copied, spelling.length()).toString();
    }

    private static String translate(String raw, int[] offsets) {
        var result = new StringBuilder(raw.length());
        boolean oddBackslashRun = false;
        boolean previousWasEscape = false;
        for (int at = 0; at < raw.length();) {
            offsets[result.length()] = at;
            char ch = raw.charAt(at++);
            boolean escape =
                ch == '\\' && (!oddBackslashRun || previousWasEscape) && at < raw.length() && raw.charAt(at) == 'u';
            if (escape) {
                int start = at - 1;
                do {
                    at++;
                } while (at < raw.length() && raw.charAt(at) == 'u');
                int value = 0;
                for (int i = 0; i < 4; i++, at++) {
                    int digit = at < raw.length() && raw.charAt(at) <= 0x7f ? Character.digit(raw.charAt(at), 16) : -1;
                    if (digit < 0) {
                        throw new IllegalArgumentException("Invalid Unicode escape at offset " + start);
                    }
                    value = value * 16 + digit;
                }
                ch = (char)value;
            }
            // A translated backslash counts towards the run but is never rescanned as a new escape.
            result.append(ch);
            oddBackslashRun = ch == '\\' && !oddBackslashRun;
            previousWasEscape = escape;
        }
        offsets[result.length()] = raw.length();
        return result.toString();
    }

    private void scanJava() {
        int limit = translated.length();
        for (int at = 0; at < limit;) {
            char ch = translated.charAt(at);
            if (isWhitespace(ch)) {
                at++;
            } else if (translated.startsWith("//", at)) {
                at += 2;
                while (at < limit && !isLineTerminator(translated.charAt(at))) {
                    at++;
                }
            } else if (translated.startsWith("/*", at)) {
                int close = translated.indexOf("*/", at + 2);
                if (close < 0) {
                    return;
                }
                if (close > at + 2 && translated.charAt(at + 2) == '*') {
                    docComments.add(new DocComment(at + 3, close));
                }
                at = close + 2;
            } else if (ch == '\'' || ch == '"') {
                int end = quotedEnd(at, ch);
                javaTokens.add(new Token(rawOffset(at), rawOffset(end), translated.substring(at, end)));
                at = end;
            } else {
                at = scanName(at, limit, javaTokens, false);
            }
        }
    }

    private int quotedEnd(int start, char quote) {
        boolean textBlock = translated.startsWith("\"\"\"", start);
        int at = start + (textBlock ? 3 : 1);
        while (at < translated.length()) {
            char ch = translated.charAt(at);
            if (ch == '\\') {
                at = Math.min(at + 2, translated.length());
            } else if (textBlock && translated.startsWith("\"\"\"", at)) {
                return at + 3;
            } else if (!textBlock && ch == quote) {
                return at + 1;
            } else {
                at++;
            }
        }
        return at;
    }

    private List<Token> docTokens(int start, int end) {
        int from = translatedOffset(start);
        int to = translatedOffset(docEnd(end));
        if (from < 0) {
            return List.of();
        }
        int index = firstEndingAfter(docComments, from);
        if (index == docComments.size()) {
            return List.of();
        }
        DocComment comment = docComments.get(index);
        if (from < comment.start() || to > comment.end()) {
            return List.of();
        }
        var tokens = new ArrayList<Token>();
        for (int at = from; at < to;) {
            char ch = translated.charAt(at);
            if (ch == '\f') {
                at = afterDocFormFeed(at, to);
            } else if (isWhitespace(ch)) {
                at++;
            } else if (ch == '*' && isDocMargin(at, comment.start())) {
                do {
                    at++;
                } while (at < to && translated.charAt(at) == '*');
            } else {
                at = scanName(at, to, tokens, true);
            }
        }
        return tokens;
    }

    private boolean isDocMargin(int star, int commentStart) {
        int at = star;
        while (at > commentStart) {
            char ch = translated.charAt(--at);
            if (isLineTerminator(ch) || ch == '\f') {
                return true;
            }
            if (ch != ' ' && ch != '\t') {
                return false;
            }
        }
        return true;
    }

    private int afterDocFormFeed(int at, int limit) {
        // Javac drops form feed from the doc text and handles the following material as a new comment line.
        do {
            int content = ++at;
            while (content < limit && (translated.charAt(content) == ' ' || translated.charAt(content) == '\t'
                || translated.charAt(content) == '\f')) {
                content++;
            }
            if (content < limit && translated.charAt(content) == '*') {
                do {
                    content++;
                } while (content < limit && translated.charAt(content) == '*');
                at = content;
            }
        } while (at < limit && translated.charAt(at) == '\f');
        return at;
    }

    private int scanName(int start, int limit, List<Token> tokens, boolean documentation) {
        int codePoint = translated.codePointAt(start);
        int end = start + Character.charCount(codePoint);
        StringBuilder spelling = null;
        List<DocGap> gaps = null;
        if (Character.isJavaIdentifierStart(codePoint)) {
            int part = end;
            while (part < limit) {
                if (documentation && translated.charAt(part) == '\f') {
                    int afterGap = afterDocFormFeed(part, limit);
                    if (afterGap >= limit || !Character.isJavaIdentifierPart(translated.codePointAt(afterGap))) {
                        break;
                    }
                    if (spelling == null) {
                        spelling = new StringBuilder(translated.substring(start, part));
                    }
                    if (gaps == null) {
                        gaps = new ArrayList<>();
                    }
                    gaps.add(new DocGap(spelling.length(), rawOffset(part), rawOffset(afterGap)));
                    part = afterGap;
                }
                codePoint = translated.codePointAt(part);
                if (!Character.isJavaIdentifierPart(codePoint)) {
                    break;
                }
                int next = part + Character.charCount(codePoint);
                // Javac 17 filters ignorable BMP characters while forming the interned identifier.
                if (Character.isIdentifierIgnorable(translated.charAt(part))) {
                    if (spelling == null) {
                        spelling = new StringBuilder(translated.substring(start, part));
                    }
                } else if (spelling != null) {
                    spelling.appendCodePoint(codePoint);
                }
                part = next;
            }
            end = part;
        }
        String text = spelling == null ? translated.substring(start, end) : spelling.toString();
        if (gaps != null) {
            gapsByToken.put(rawOffset(start), gaps);
        }
        tokens.add(new Token(rawOffset(start), rawOffset(end), text));
        return end;
    }

    private int rawOffset(int translatedOffset) {
        return rawOffsets == null ? translatedOffset : rawOffsets[translatedOffset];
    }

    private int translatedOffset(int rawOffset) {
        return rawOffsets == null ? rawOffset : Arrays.binarySearch(rawOffsets, 0, translated.length() + 1, rawOffset);
    }

    private static boolean isWhitespace(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\f' || isLineTerminator(ch);
    }

    private static boolean isLineTerminator(char ch) {
        return ch == '\r' || ch == '\n';
    }

    private static int firstEndingAfter(List<? extends Span> spans, int offset) {
        int low = 0;
        int high = spans.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (spans.get(middle).end() <= offset) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    private interface Span {
        int end();
    }

    private record DocComment(int start, int end) implements Span {
    }

    private record DocGap(int spellingOffset, int start, int end) {
    }

    record Token(int start, int end, String text) implements Span {
        boolean isIdentifier() {
            return Character.isJavaIdentifierStart(text.codePointAt(0));
        }
    }
}
