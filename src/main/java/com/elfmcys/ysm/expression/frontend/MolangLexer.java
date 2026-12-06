package com.elfmcys.ysm.expression.frontend;

import dev.semaweave.compilation.TaskContext;

import java.util.Locale;

final class MolangLexer {
    enum Kind {
        EOF, SEGMENT_END, CONTINUATION, SECTION, INVALID, IDENTIFIER, FLOAT, STRING, TRUE, FALSE, BREAK, CONTINUE,
        RETURN, DOT, BANG, AND_AND, OR_OR, LT, LTE, GT, GTE, EQ, EQ_EQ, BANG_EQ, STAR, SLASH, PLUS, MINUS, LPAREN,
        RPAREN, LBRACE, RBRACE, QUESTION_QUESTION, QUESTION, COLON, ARROW, LBRACKET, RBRACKET, COMMA, SEMICOLON;

        int openingDelimiter() {
            return switch (this) {
                case LPAREN -> 0;
                case LBRACKET -> 1;
                case LBRACE -> 2;
                default -> -1;
            };
        }

        int closingDelimiter() {
            return switch (this) {
                case RPAREN -> 0;
                case RBRACKET -> 1;
                case RBRACE -> 2;
                default -> -1;
            };
        }
    }

    record Token(Kind kind, String text, int segmentIndex, int offset) {
        Token withKind(Kind kind) {
            return new Token(kind, text, segmentIndex, offset);
        }
    }

    private final String source;
    private final int segmentIndex;
    private final boolean lineComments;
    private int offset;

    private final TaskContext task;

    MolangLexer(String source, int segmentIndex, boolean lineComments, TaskContext task) {
        this.task = task;
        this.source = source;
        this.segmentIndex = segmentIndex;
        this.lineComments = lineComments;
    }

    Token next() {
        skipIgnored();
        if (offset == source.length()) {
            return token(Kind.EOF, null, offset);
        }
        var start = offset;
        var current = source.charAt(offset++);
        if (asciiLetter(current) || current == '_') {
            while (offset < source.length()) {
                if ((offset & 255) == 0)
                    task.checkCancelled();
                var value = source.charAt(offset);
                if (!asciiLetter(value) && !asciiDigit(value) && value != '_') {
                    break;
                }
                offset++;
            }
            var word = source.substring(start, offset).toLowerCase(Locale.ROOT);
            return token(switch (word) {
                case "true" -> Kind.TRUE;
                case "false" -> Kind.FALSE;
                case "break" -> Kind.BREAK;
                case "continue" -> Kind.CONTINUE;
                case "return" -> Kind.RETURN;
                default -> Kind.IDENTIFIER;
            }, word, start);
        }
        if (asciiDigit(current) || current == '.' && offset < source.length() && asciiDigit(source.charAt(offset))) {
            return number(start, current);
        }
        if (current == '\'' || current == '"') {
            return string(start, current);
        }
        return switch (current) {
            case '.' -> token(Kind.DOT, null, start);
            case '!' -> match('=') ? token(Kind.BANG_EQ, null, start) : token(Kind.BANG, null, start);
            case '&' -> requiredPair('&', Kind.AND_AND, start);
            case '|' -> requiredPair('|', Kind.OR_OR, start);
            case '<' -> match('=') ? token(Kind.LTE, null, start) : token(Kind.LT, null, start);
            case '>' -> match('=') ? token(Kind.GTE, null, start) : token(Kind.GT, null, start);
            case '=' -> match('=') ? token(Kind.EQ_EQ, null, start) : token(Kind.EQ, null, start);
            case '-' -> match('>') ? token(Kind.ARROW, null, start) : token(Kind.MINUS, null, start);
            case '?' -> match('?') ? token(Kind.QUESTION_QUESTION, null, start) : token(Kind.QUESTION, null, start);
            case '*' -> token(Kind.STAR, null, start);
            case '/' -> token(Kind.SLASH, null, start);
            case '+' -> token(Kind.PLUS, null, start);
            case '(' -> token(Kind.LPAREN, null, start);
            case ')' -> token(Kind.RPAREN, null, start);
            case '{' -> token(Kind.LBRACE, null, start);
            case '}' -> token(Kind.RBRACE, null, start);
            case ':' -> token(Kind.COLON, null, start);
            case '[' -> token(Kind.LBRACKET, null, start);
            case ']' -> token(Kind.RBRACKET, null, start);
            case ',' -> token(Kind.COMMA, null, start);
            case ';' -> token(Kind.SEMICOLON, null, start);
            default -> token(Kind.INVALID, "invalid character '" + current + "'", start);
        };
    }

    private void skipIgnored() {
        while (offset < source.length()) {
            if ((offset & 255) == 0)
                task.checkCancelled();
            var current = source.charAt(offset);
            if (Character.isWhitespace(current)) {
                offset++;
                continue;
            }
            if (lineComments && current == '/' && offset + 1 < source.length() && source.charAt(offset + 1) == '/') {
                offset += 2;
                while (offset < source.length() && source.charAt(offset) != '\n' && source.charAt(offset) != '\r') {
                    if ((offset & 255) == 0)
                        task.checkCancelled();
                    offset++;
                }
                continue;
            }
            return;
        }
    }

    private Token number(int start, char first) {
        var sawDot = first == '.';
        while (offset < source.length()) {
            if ((offset & 255) == 0)
                task.checkCancelled();
            var current = source.charAt(offset);
            if (asciiDigit(current)) {
                offset++;
            } else if (current == '.' && !sawDot) {
                sawDot = true;
                offset++;
            } else {
                break;
            }
        }
        if (offset < source.length() && (source.charAt(offset) == 'e' || source.charAt(offset) == 'E')) {
            offset++;
            if (offset < source.length() && (source.charAt(offset) == '+' || source.charAt(offset) == '-')) {
                offset++;
            }
            var exponentStart = offset;
            while (offset < source.length() && asciiDigit(source.charAt(offset))) {
                if ((offset & 255) == 0)
                    task.checkCancelled();
                offset++;
            }
            if (exponentStart == offset) {
                return token(Kind.INVALID, "numeric exponent has no digits", start);
            }
        }
        return token(Kind.FLOAT, source.substring(start, offset), start);
    }

    private Token string(int start, char quote) {
        while (offset < source.length()) {
            if ((offset & 255) == 0)
                task.checkCancelled();
            if (source.charAt(offset++) == quote) {
                if (quote == '\'')
                    return token(Kind.STRING, source.substring(start + 1, offset - 1), start);
                return token(Kind.INVALID, "double-quoted strings are not supported", start);
            }
        }
        return token(Kind.INVALID, "unclosed string literal", start);
    }

    private Token requiredPair(char expected, Kind kind, int start) {
        if (!match(expected)) {
            return token(Kind.INVALID, "expected paired '" + expected + "'", start);
        }
        return token(kind, null, start);
    }

    private boolean match(char expected) {
        if (offset >= source.length() || source.charAt(offset) != expected) {
            return false;
        }
        offset++;
        return true;
    }

    private Token token(Kind kind, String text, int offset) {
        return new Token(kind, text, segmentIndex, offset);
    }

    private static boolean asciiLetter(char value) {
        return value >= 'a' && value <= 'z' || value >= 'A' && value <= 'Z';
    }

    private static boolean asciiDigit(char value) {
        return value >= '0' && value <= '9';
    }
}
