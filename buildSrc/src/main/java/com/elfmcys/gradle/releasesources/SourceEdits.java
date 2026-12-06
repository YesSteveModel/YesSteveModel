package com.elfmcys.gradle.releasesources;

import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Edits in original UTF-16 coordinates, with a position map for the surviving name tokens.
 */
final class SourceEdits {
    private final String text;
    private final NavigableMap<Integer, Integer> deltas = new TreeMap<>();

    SourceEdits(SourceInput source, NavigableMap<Integer, Edit> edits) {
        String original = source.getCharContent(false);
        var rendered = new StringBuilder(original.length());
        int previousEnd = 0;
        for (var entry : edits.entrySet()) {
            int start = entry.getKey();
            Edit edit = entry.getValue();
            if (start < previousEnd) {
                throw new IllegalStateException(source.location(start) + ": Overlapping source edits");
            }
            rendered.append(original, previousEnd, start).append(edit.replacement());
            previousEnd = edit.end();
            deltas.put(previousEnd, rendered.length() - previousEnd);
        }
        rendered.append(original, previousEnd, original.length());
        text = rendered.toString();
    }

    String text() {
        return text;
    }

    int targetPosition(int originalPosition) {
        var delta = deltas.floorEntry(originalPosition);
        return delta == null ? originalPosition : originalPosition + delta.getValue();
    }

    record Edit(int end, String replacement) {
    }
}
