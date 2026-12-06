package com.elfmcys.ysm.expression.frontend;

import dev.semaweave.compilation.TaskContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.elfmcys.ysm.expression.frontend.MolangLexer.Kind;
import static com.elfmcys.ysm.expression.frontend.MolangLexer.Token;

final class MolangSourceSegments {
    private final ArrayList<Token> tokens = new ArrayList<>();
    private final int[] segmentEnds;
    private final int[] closes;
    private final TaskContext task;

    MolangSourceSegments(List<String> sources, boolean lineComments, TaskContext task) {
        this.task = task;
        segmentEnds = new int[sources.size()];
        int segmentIndex = 0;
        for (var source : sources) {
            var lexer = new MolangLexer(source, segmentIndex, lineComments, task);
            Token token;
            while ((token = lexer.next()).kind() != Kind.EOF) {
                tokens.add(token);
            }
            segmentEnds[segmentIndex] = tokens.size();
            tokens.add(++segmentIndex == segmentEnds.length ? token : token.withKind(Kind.SEGMENT_END));
        }
        closes = new int[tokens.size()];
        Arrays.fill(closes, -1);
        pairDelimiters();
        markContinuations();
    }

    Token token(int index) {
        return tokens.get(index);
    }

    int tokenCount() {
        return tokens.size() - segmentEnds.length + 1;
    }

    int next(int index) {
        do {
            index++;
        } while (token(index).kind() == Kind.CONTINUATION);
        return index;
    }

    int closingIndex(int openingIndex) {
        return closes[openingIndex];
    }

    int resume(int start, int blockEnd) {
        // A matched group is opaque to an enclosing statement's recovery, even if its own grammar was invalid.
        int end = blockEnd < 0 ? tokens.size() - 1 : blockEnd;
        for (int index = start; index < end;) {
            task.checkCancelled();
            var token = token(index);
            if (token.kind() == Kind.SEMICOLON || token.kind() == Kind.SEGMENT_END)
                return next(index);
            if (token.kind().openingDelimiter() >= 0) {
                var close = closes[index];
                if (close < 0) {
                    var segmentEnd = segmentEnds[token.segmentIndex()];
                    return segmentEnd >= end ? end : next(segmentEnd);
                }
                index = close + 1;
            } else {
                index++;
            }
        }
        return end;
    }

    private void pairDelimiters() {
        var pending = new ArrayDeque<Integer>();
        var openCounts = new int[3];
        for (int index = 0; index < tokens.size(); index++) {
            task.checkCancelled();
            var kind = token(index).kind();
            if (kind == Kind.LBRACKET && markSection(index)) {
                continue;
            }
            var opener = kind.openingDelimiter();
            if (opener >= 0) {
                openCounts[opener]++;
                pending.push(index);
            }
            var closer = kind.closingDelimiter();
            if (closer >= 0 && openCounts[closer] != 0) {
                // A missing inner delimiter must not hide the known end of an enclosing block.
                int openIndex;
                int delimiter;
                do {
                    openIndex = pending.pop();
                    delimiter = token(openIndex).kind().openingDelimiter();
                    openCounts[delimiter]--;
                } while (delimiter != closer);
                closes[openIndex] = index;
            }
        }
    }

    private boolean markSection(int index) {
        if (index > 0) {
            var previous = token(index - 1).kind();
            if (previous != Kind.SEGMENT_END && previous != Kind.SEMICOLON && previous != Kind.LBRACE)
                return false;
        }
        var left = token(index);
        var following = token(index + 1);
        if (following.segmentIndex() != left.segmentIndex() || following.offset() != left.offset() + 1)
            return false;
        if (following.kind() == Kind.STRING) {
            var separator = token(index + 2);
            if (separator.kind() != Kind.SEMICOLON
                || separator.offset() != following.offset() + following.text().length() + 2)
                return false;
            tokens.set(index + 1, following.withKind(Kind.CONTINUATION));
        } else if (following.kind() != Kind.SEMICOLON) {
            return false;
        }
        tokens.set(index, left.withKind(Kind.SECTION));
        return true;
    }

    private void markContinuations() {
        var pending = new ArrayDeque<Integer>();
        for (int index = 0; index < tokens.size(); index++) {
            task.checkCancelled();
            if (closes[index] >= 0) {
                pending.push(index);
            } else if (!pending.isEmpty()) {
                var opener = pending.peek();
                if (index == closes[opener]) {
                    pending.pop();
                } else if (token(index).kind() == Kind.SEGMENT_END && token(opener).kind() != Kind.LBRACE) {
                    tokens.set(index, token(index).withKind(Kind.CONTINUATION));
                }
            }
        }
    }
}
