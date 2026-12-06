package com.elfmcys.ysm.expression.frontend;

import dev.semaweave.compilation.TaskContext;
import dev.semaweave.program.ProgramNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static com.elfmcys.ysm.expression.frontend.MolangLexer.Kind;
import static com.elfmcys.ysm.expression.frontend.MolangLexer.Token;

final class MolangSourceParser {
    private final MolangFrontend.SourceLocation location;
    private final MolangLexer lexer;
    private final MolangSourceSegments segments;
    private final boolean recover;
    private final TaskContext task;
    private final TreeSet<MolangFrontend.ReferencedSymbol> references =
        new TreeSet<>(MolangFrontend.ReferencedSymbol.ORDER);
    private final ArrayList<MolangFrontend.ReferencedSymbol> tentativeReferences = new ArrayList<>();
    private final ArrayList<MolangFrontend.SourceFailure> failures = new ArrayList<>();

    private Token current;
    private int cursor = -1;
    private int tokenCount;
    private int nodeCount;
    private int depth;
    private int maximumDepth;

    MolangSourceParser(String source, MolangFrontend.SourceLocation location, TaskContext task) {
        this.location = location;
        this.task = task;
        this.lexer = new MolangLexer(source, 0, true, task);
        this.segments = null;
        this.recover = false;
    }

    MolangSourceParser(MolangSourceSegments segments, MolangFrontend.SourceLocation location, TaskContext task,
        boolean recover) {
        this.location = location;
        this.task = task;
        this.lexer = null;
        this.segments = segments;
        this.recover = recover;
    }

    Result parse(MolangFrontend.SourceMode mode) throws MolangFrontendException {
        advance();
        var roots = parseStatements(mode);
        if (roots.isEmpty()) {
            roots.add(node(new ProgramNode.Unset()));
        }
        var localCount = (int)references.stream().filter(value -> value.domain() == ProgramNode.SymbolDomain.LOCAL)
            .map(MolangFrontend.ReferencedSymbol::name).distinct().count();
        return new Result(List.copyOf(roots), List.copyOf(references), List.copyOf(failures),
            segments == null ? tokenCount : segments.tokenCount(), nodeCount, maximumDepth, localCount);
    }

    private enum ParseKind {
        EXPRESSION, PREFIX, POSTFIX, ARGUMENTS, ROOTS, BLOCK
    }

    private static final class ParseFrame {
        private final ParseKind kind;
        private final int minimum;
        private int state;
        private ProgramNode left;
        private ProgramNode yes;
        private Operator operator;
        private ProgramNode.UnaryOperator unary;
        private List<String> parts;
        private Token name;
        private int closeIndex = -1;
        private final ArrayList<ProgramNode> nodes = new ArrayList<>();

        private ParseFrame(ParseKind kind, int minimum) {
            this.kind = kind;
            this.minimum = minimum;
        }
    }

    private record Statement(ParseFrame owner, int start, int referenceCount, int nodeCount, int depth,
        int maximumDepth) {
    }

    private ArrayList<ProgramNode> parseStatements(MolangFrontend.SourceMode mode) throws MolangFrontendException {
        var pending = new ArrayDeque<ParseFrame>();
        var statements = new ArrayDeque<Statement>();
        var roots = new ParseFrame(ParseKind.ROOTS, 0);
        pending.push(roots);
        while (!pending.isEmpty()) {
            try {
                parseFrames(mode, pending, statements);
            } catch (MolangFrontendException failure) {
                if (statements.isEmpty()) {
                    throw failure;
                }
                var statement = statements.pop();
                while (pending.peek() != statement.owner()) {
                    pending.pop();
                }
                recoverStatement(statement, failure);
            }
        }
        return roots.nodes;
    }

    private void parseFrames(MolangFrontend.SourceMode mode, ArrayDeque<ParseFrame> pending,
        ArrayDeque<Statement> statements) throws MolangFrontendException {
        ProgramNode value = null;
        List<ProgramNode> arguments = List.of();
        while (!pending.isEmpty()) {
            task.checkCancelled();
            var frame = pending.peek();
            switch (frame.kind) {
                case EXPRESSION -> {
                    if (frame.state == 0) {
                        depth++;
                        maximumDepth = Math.max(maximumDepth, depth);
                        frame.state = 1;
                        pending.push(new ParseFrame(ParseKind.PREFIX, 0));
                        continue;
                    }
                    if (frame.state == 1)
                        frame.left = value;
                    else if (frame.state == 2) {
                        frame.yes = value;
                        if (accept(Kind.COLON)) {
                            frame.state = 3;
                            pending.push(new ParseFrame(ParseKind.EXPRESSION, PREC_CONDITIONAL));
                            continue;
                        }
                        frame.left =
                            node(new ProgramNode.Conditional(frame.left, frame.yes, node(new ProgramNode.Unset())));
                    } else if (frame.state == 3) {
                        frame.left = node(new ProgramNode.Conditional(frame.left, frame.yes, value));
                    } else if (frame.state == 4) {
                        frame.left = switch (frame.operator.kind()) {
                            case COALESCE -> node(new ProgramNode.Coalesce(frame.left, value));
                            case ASSIGN -> node(new ProgramNode.Assignment(frame.left, value));
                            case ARROW -> node(new ProgramNode.WithContext(frame.left, value));
                            default -> node(new ProgramNode.Binary(frame.operator.binary(), frame.left, value));
                        };
                    }
                    if (current.kind() == Kind.QUESTION && PREC_CONDITIONAL >= frame.minimum) {
                        advance();
                        frame.state = 2;
                        pending.push(new ParseFrame(ParseKind.EXPRESSION, PREC_CONDITIONAL));
                        continue;
                    }
                    var operator = binary(current.kind());
                    if (operator == null || operator.precedence() < frame.minimum) {
                        value = frame.left;
                        depth--;
                        pending.pop();
                        continue;
                    }
                    if (operator.kind() == OpKind.ASSIGN && !assignable(frame.left)) {
                        fail(MolangFrontendException.Kind.SYNTAX, "invalid assignment target");
                    }
                    advance();
                    frame.operator = operator;
                    frame.state = 4;
                    var rightPrecedence =
                        operator.kind() == OpKind.ASSIGN ? operator.precedence() : operator.precedence() + 1;
                    pending.push(new ParseFrame(ParseKind.EXPRESSION, rightPrecedence));
                }
                case PREFIX -> {
                    if (frame.state != 0) {
                        if (frame.state == 1)
                            value = lowerCall(frame.name, frame.parts, arguments);
                        if (frame.state == 2) {
                            require(Kind.RPAREN, "expected ')'");
                            advance();
                        }
                        if (frame.state == 4)
                            value = node(new ProgramNode.Unary(frame.unary, value));
                        if (frame.state == 5)
                            value = node(new ProgramNode.Control(ProgramNode.ControlOperator.RETURN,
                                java.util.Optional.of(value)));
                        if (frame.state <= 3) {
                            frame.state = 6;
                            var postfix = new ParseFrame(ParseKind.POSTFIX, 0);
                            postfix.left = value;
                            pending.push(postfix);
                            continue;
                        }
                        pending.pop();
                        continue;
                    }
                    switch (current.kind()) {
                        case IDENTIFIER -> {
                            frame.name = current;
                            frame.parts = new ArrayList<>();
                            frame.parts.add(MolangNames.identifier(current.text()));
                            advance();
                            while (accept(Kind.DOT)) {
                                require(Kind.IDENTIFIER, "expected identifier after '.'");
                                frame.parts.add(MolangNames.identifier(current.text()));
                                advance();
                            }
                            if (accept(Kind.LPAREN)) {
                                frame.state = 1;
                                pending.push(new ParseFrame(ParseKind.ARGUMENTS, 0));
                            } else {
                                value = lowerRead(frame.name, frame.parts);
                                frame.state = 6;
                                var postfix = new ParseFrame(ParseKind.POSTFIX, 0);
                                postfix.left = value;
                                pending.push(postfix);
                            }
                        }
                        case LPAREN -> {
                            advance();
                            frame.state = 2;
                            pending.push(new ParseFrame(ParseKind.EXPRESSION, 0));
                        }
                        case LBRACE -> {
                            var block = new ParseFrame(ParseKind.BLOCK, 0);
                            if (recover) {
                                block.closeIndex = segments.closingIndex(cursor);
                            }
                            advance();
                            frame.state = 3;
                            pending.push(block);
                        }
                        case PLUS, MINUS, BANG -> {
                            frame.unary = current.kind() == Kind.PLUS ? ProgramNode.UnaryOperator.POSITIVE
                                : current.kind() == Kind.MINUS ? ProgramNode.UnaryOperator.NEGATE
                                    : ProgramNode.UnaryOperator.LOGICAL_NOT;
                            advance();
                            frame.state = 4;
                            pending.push(new ParseFrame(ParseKind.EXPRESSION, PREC_PREFIX));
                        }
                        case RETURN -> {
                            advance();
                            if (statementEnd(current.kind(), Kind.RBRACE) || current.kind() == Kind.EOF) {
                                value = node(new ProgramNode.Control(ProgramNode.ControlOperator.RETURN,
                                    java.util.Optional.empty()));
                                pending.pop();
                            } else {
                                frame.state = 5;
                                pending.push(new ParseFrame(ParseKind.EXPRESSION, 0));
                            }
                        }
                        case BREAK, CONTINUE -> {
                            value = node(
                                new ProgramNode.Control(current.kind() == Kind.BREAK ? ProgramNode.ControlOperator.BREAK
                                    : ProgramNode.ControlOperator.CONTINUE, java.util.Optional.empty()));
                            advance();
                            pending.pop();
                        }
                        case FLOAT -> {
                            var token = current;
                            advance();
                            try {
                                value = node(ProgramNode.F32.of(Float.parseFloat(token.text())));
                            } catch (NumberFormatException failure) {
                                throw failure(MolangFrontendException.Kind.SYNTAX, token, "invalid numeric literal",
                                    failure);
                            }
                            pending.pop();
                        }
                        case STRING -> {
                            value = node(new ProgramNode.StringLiteral(current.text()));
                            advance();
                            pending.pop();
                        }
                        case TRUE, FALSE -> {
                            value = node(new ProgramNode.Bool(current.kind() == Kind.TRUE));
                            advance();
                            pending.pop();
                        }
                        default -> throw syntaxFailure("expected expression");
                    }
                }
                case POSTFIX -> {
                    if (frame.state == 1) {
                        require(Kind.RBRACKET, "expected ']'");
                        advance();
                        frame.left = node(new ProgramNode.Index(frame.left, value));
                        frame.state = 0;
                    }
                    if (accept(Kind.DOT)) {
                        require(Kind.IDENTIFIER, "expected identifier after '.'");
                        frame.left = node(new ProgramNode.Member(frame.left, MolangNames.identifier(current.text())));
                        advance();
                    } else if (accept(Kind.LBRACKET)) {
                        frame.state = 1;
                        pending.push(new ParseFrame(ParseKind.EXPRESSION, 0));
                    } else {
                        if (current.kind() == Kind.LPAREN)
                            fail(MolangFrontendException.Kind.UNSUPPORTED, "only named symbols may be invoked");
                        value = frame.left;
                        pending.pop();
                    }
                }
                case ARGUMENTS -> {
                    if (frame.state == 1) {
                        frame.nodes.add(value);
                        if (accept(Kind.RPAREN)) {
                            arguments = List.copyOf(frame.nodes);
                            pending.pop();
                            continue;
                        }
                        require(Kind.COMMA, "expected ',' between arguments");
                        advance();
                        pending.push(new ParseFrame(ParseKind.EXPRESSION, 0));
                        continue;
                    }
                    if (accept(Kind.RPAREN)) {
                        arguments = List.copyOf(frame.nodes);
                        pending.pop();
                    } else {
                        frame.state = 1;
                        pending.push(new ParseFrame(ParseKind.EXPRESSION, 0));
                    }
                }
                case ROOTS, BLOCK -> {
                    var block = frame.kind == ParseKind.BLOCK;
                    var end = block ? Kind.RBRACE : Kind.EOF;
                    if (frame.state == 1) {
                        if (!statementEnd(current.kind(), end)) {
                            fail(MolangFrontendException.Kind.SYNTAX,
                                block ? "expected ';' or '}'" : "expected ';' or end of source");
                        }
                        frame.nodes.add(value);
                        frame.state = 0;
                        if (recover) {
                            statements.pop();
                            if (statements.isEmpty()) {
                                tentativeReferences.clear();
                            }
                        }
                    }
                    while (current.kind() == Kind.SEMICOLON || current.kind() == Kind.SEGMENT_END) {
                        advance();
                    }
                    if (block && current.kind() == Kind.EOF)
                        fail(MolangFrontendException.Kind.SYNTAX, "unclosed block");
                    if (current.kind() == end) {
                        if (block) {
                            advance();
                            value = node(new ProgramNode.Block(frame.nodes));
                        }
                        pending.pop();
                    } else {
                        if (recover) {
                            statements.push(new Statement(frame, cursor, tentativeReferences.size(), nodeCount, depth,
                                maximumDepth));
                        }
                        frame.state = 1;
                        if (consumeNoOpStatement(mode, end)) {
                            value = node(new ProgramNode.Unset());
                        } else {
                            pending.push(new ParseFrame(ParseKind.EXPRESSION, 0));
                        }
                    }
                }
            }
        }
    }

    private static boolean statementEnd(Kind kind, Kind end) {
        return kind == Kind.SEMICOLON || kind == Kind.SEGMENT_END || kind == end;
    }

    private boolean consumeNoOpStatement(MolangFrontend.SourceMode mode, Kind end) throws MolangFrontendException {
        if (segments == null) {
            return false;
        }
        var kind = current.kind();
        if (kind == Kind.SECTION) {
            advance();
            return true;
        }
        boolean quotedComment = kind == Kind.STRING && mode == MolangFrontend.SourceMode.INSTRUCTION;
        if (kind == Kind.RBRACKET || quotedComment) {
            var next = segments.token(segments.next(cursor));
            var comment = quotedComment && statementEnd(next.kind(), end);
            var section = kind == Kind.RBRACKET && next.kind() == Kind.SEMICOLON
                && next.segmentIndex() == current.segmentIndex() && next.offset() == current.offset() + 1;
            if (comment || section) {
                advance();
                return true;
            }
        }
        return false;
    }

    private void recoverStatement(Statement statement, MolangFrontendException failure) {
        // Nested statements remain tentative until every enclosing statement reaches its terminator.
        while (tentativeReferences.size() > statement.referenceCount()) {
            references.remove(tentativeReferences.remove(tentativeReferences.size() - 1));
        }
        failures.add(failure.sourceFailure());
        depth = statement.depth();
        maximumDepth = statement.maximumDepth();
        nodeCount = statement.nodeCount();
        var owner = statement.owner();
        owner.nodes.add(node(new ProgramNode.Unset()));
        owner.state = 0;
        cursor = segments.resume(statement.start(), owner.closeIndex);
        current = segments.token(cursor);
    }

    private ProgramNode lowerRead(Token name, List<String> parts) throws MolangFrontendException {
        var root = parts.get(0);
        if (root.equals("null") && parts.size() == 1) {
            return node(new ProgramNode.Unset());
        }
        if ((root.equals("roaming") || root.equals("r")) && parts.size() == 2) {
            return symbol(ProgramNode.SymbolDomain.INSTANCE,
                com.elfmcys.ysm.api.molang.MolangNames.roamingSlot(parts.get(1)), ProgramNode.AccessForm.READ,
                List.of());
        }
        if ((root.equals("v") || root.equals("variable")) && parts.size() >= 2) {
            if (parts.get(1).equals("roaming") && parts.size() == 3) {
                return symbol(ProgramNode.SymbolDomain.INSTANCE,
                    com.elfmcys.ysm.api.molang.MolangNames.roamingSlot(parts.get(2)), ProgramNode.AccessForm.READ,
                    List.of());
            }
            if (com.elfmcys.ysm.api.molang.MolangNames.isReservedRoamingSlot(parts.get(1))) {
                throw failure(MolangFrontendException.Kind.UNSUPPORTED, name,
                    "variable name uses the reserved roaming storage prefix", null);
            }
            var value = symbol(ProgramNode.SymbolDomain.INSTANCE, parts.get(1), ProgramNode.AccessForm.READ, List.of());
            return members(value, parts, 2);
        }
        if (root.equals("math") && parts.size() == 2 && parts.get(1).equals("pi")) {
            return node(ProgramNode.F32.of((float)java.lang.Math.PI));
        }
        if (root.equals("math") && parts.size() == 2 && parts.get(1).equals("e")) {
            return node(ProgramNode.F32.of((float)java.lang.Math.E));
        }
        if ((root.equals("t") || root.equals("temp")) && parts.size() >= 2) {
            var value = symbol(ProgramNode.SymbolDomain.LOCAL, parts.get(1), ProgramNode.AccessForm.READ, List.of());
            return members(value, parts, 2);
        }
        if (root.equals("args")) {
            return members(symbol(ProgramNode.SymbolDomain.LOCAL, "args", ProgramNode.AccessForm.READ, List.of()),
                parts, 1);
        }
        if (root.equals("this") && parts.size() == 1) {
            return symbol(ProgramNode.SymbolDomain.LOCAL, "_this", ProgramNode.AccessForm.READ, List.of());
        }
        if (root.equals("fn") && parts.size() >= 2) {
            var value = symbol(ProgramNode.SymbolDomain.USER_FUNCTION, MolangNames.userFunctionSymbol(parts.get(1)),
                ProgramNode.AccessForm.READ, List.of());
            return members(value, parts, 2);
        }
        var external = external(parts);
        return members(symbol(ProgramNode.SymbolDomain.EXTERNAL, external, ProgramNode.AccessForm.READ, List.of()),
            parts, Math.min(2, parts.size()));
    }

    private ProgramNode lowerCall(Token name, List<String> parts, List<ProgramNode> arguments)
        throws MolangFrontendException {
        var root = parts.get(0);
        if (parts.size() == 2 && (root.equals("query") || root.equals("q")) && parts.get(1).equals("debug_output")
            && !arguments.isEmpty()) {
            var steps = new ArrayList<ProgramNode>();
            steps.add(symbol(ProgramNode.SymbolDomain.EXTERNAL, "query:debug_output_begin",
                ProgramNode.AccessForm.INVOKE, List.of()));
            for (var argument : arguments)
                steps.add(symbol(ProgramNode.SymbolDomain.EXTERNAL, "query:debug_output_append",
                    ProgramNode.AccessForm.INVOKE, List.of(argument)));
            steps.add(symbol(ProgramNode.SymbolDomain.EXTERNAL, "query:debug_output_end", ProgramNode.AccessForm.INVOKE,
                List.of()));
            return node(
                new ProgramNode.Conditional(
                    symbol(ProgramNode.SymbolDomain.EXTERNAL, "query:debug_output_enabled",
                        ProgramNode.AccessForm.INVOKE, List.of()),
                    node(new ProgramNode.Block(steps)), node(new ProgramNode.Unset())));
        }
        if (parts.size() == 1 && root.equals("loop")) {
            if (arguments.size() != 2) {
                throw failure(MolangFrontendException.Kind.SYNTAX, name, "loop requires two arguments", null);
            }
            return node(new ProgramNode.Loop(arguments.get(0), arguments.get(1)));
        }
        if (parts.size() == 1 && root.equals("for_each")) {
            if (arguments.size() != 3 || !(arguments.get(0) instanceof ProgramNode.Symbol local)
                || local.ref().domain() != ProgramNode.SymbolDomain.LOCAL
                || local.accessForm() != ProgramNode.AccessForm.READ) {
                throw failure(MolangFrontendException.Kind.SYNTAX, name,
                    "for_each requires a direct t.* local as its first argument", null);
            }
            return node(new ProgramNode.ForEach(local.ref(), arguments.get(1), arguments.get(2)));
        }
        if (root.equals("fn") && parts.size() == 2) {
            return symbol(ProgramNode.SymbolDomain.USER_FUNCTION, MolangNames.userFunctionSymbol(parts.get(1)),
                ProgramNode.AccessForm.INVOKE, arguments);
        }
        if ((root.equals("v") || root.equals("variable")) && parts.size() == 2) {
            return symbol(ProgramNode.SymbolDomain.INSTANCE, parts.get(1), ProgramNode.AccessForm.INVOKE, arguments);
        }
        if ((root.equals("t") || root.equals("temp")) && parts.size() == 2) {
            return symbol(ProgramNode.SymbolDomain.LOCAL, parts.get(1), ProgramNode.AccessForm.INVOKE, arguments);
        }
        if (parts.size() > 2) {
            throw failure(MolangFrontendException.Kind.UNSUPPORTED, name,
                "invocation through a struct member is not representable in Portable Program V1", null);
        }
        return symbol(ProgramNode.SymbolDomain.EXTERNAL, external(parts), ProgramNode.AccessForm.INVOKE, arguments);
    }

    private ProgramNode members(ProgramNode value, List<String> parts, int first) {
        var result = value;
        for (var index = first; index < parts.size(); index++) {
            result = node(new ProgramNode.Member(result, parts.get(index)));
        }
        return result;
    }

    private String external(List<String> parts) {
        var root = parts.get(0);
        var member = parts.size() == 1 ? root : parts.get(1);
        if (parts.size() == 1) {
            return "global:" + member;
        }
        var namespace = switch (root) {
            case "q", "query" -> "query";
            case "c", "context" -> "ysm.context";
            case "math" -> "math";
            case "ysm", "ctrl" -> root;
            default -> root;
        };
        return namespace + ':' + member;
    }

    private ProgramNode symbol(ProgramNode.SymbolDomain domain, String name, ProgramNode.AccessForm accessForm,
        List<ProgramNode> arguments) {
        var reference = new MolangFrontend.ReferencedSymbol(domain, name, accessForm);
        if (references.add(reference) && recover) {
            tentativeReferences.add(reference);
        }
        return node(new ProgramNode.Symbol(new ProgramNode.SymbolRef(domain, name), accessForm, arguments));
    }

    private static boolean assignable(ProgramNode target) {
        return target instanceof ProgramNode.Symbol symbol && symbol.accessForm() == ProgramNode.AccessForm.READ
            || target instanceof ProgramNode.Member || target instanceof ProgramNode.Index;
    }

    private <T extends ProgramNode> T node(T value) {
        nodeCount++;
        return value;
    }

    private void advance() throws MolangFrontendException {
        if (segments == null) {
            current = lexer.next();
            tokenCount++;
            if (current.kind() == Kind.INVALID) {
                throw syntaxFailure(current.text());
            }
        } else {
            if (recover && current != null && current.kind().openingDelimiter() >= 0
                && segments.closingIndex(cursor) < 0) {
                throw syntaxFailure("unclosed delimiter");
            }
            cursor = segments.next(cursor);
            current = segments.token(cursor);
        }
    }

    private boolean accept(Kind kind) throws MolangFrontendException {
        if (current.kind() != kind) {
            return false;
        }
        advance();
        return true;
    }

    private void require(Kind kind, String message) throws MolangFrontendException {
        if (current.kind() != kind) {
            fail(MolangFrontendException.Kind.SYNTAX, message);
        }
    }

    private void fail(MolangFrontendException.Kind kind, String message) throws MolangFrontendException {
        if (kind == MolangFrontendException.Kind.SYNTAX) {
            throw syntaxFailure(message);
        }
        throw failure(kind, current, message, null);
    }

    private MolangFrontendException syntaxFailure(String message) {
        return failure(MolangFrontendException.Kind.SYNTAX, current,
            current.kind() == Kind.INVALID ? current.text() : message, null);
    }

    private MolangFrontendException failure(MolangFrontendException.Kind kind, Token token, String message,
        Throwable cause) {
        return new MolangFrontendException(kind, location, token.segmentIndex(), token.offset(), message, cause);
    }

    private static Operator binary(Kind kind) {
        return switch (kind) {
            case EQ -> new Operator(OpKind.ASSIGN, null, 1);
            case ARROW -> new Operator(OpKind.ARROW, null, 12);
            case QUESTION_QUESTION -> new Operator(OpKind.COALESCE, null, 2);
            case OR_OR -> operator(ProgramNode.BinaryOperator.OR, 5);
            case AND_AND -> operator(ProgramNode.BinaryOperator.AND, 6);
            case EQ_EQ -> operator(ProgramNode.BinaryOperator.EQ, 7);
            case BANG_EQ -> operator(ProgramNode.BinaryOperator.NEQ, 7);
            case LT -> operator(ProgramNode.BinaryOperator.LT, 8);
            case LTE -> operator(ProgramNode.BinaryOperator.LTE, 8);
            case GT -> operator(ProgramNode.BinaryOperator.GT, 8);
            case GTE -> operator(ProgramNode.BinaryOperator.GTE, 8);
            case PLUS -> operator(ProgramNode.BinaryOperator.ADD, 9);
            case MINUS -> operator(ProgramNode.BinaryOperator.SUB, 9);
            case STAR -> operator(ProgramNode.BinaryOperator.MUL, 10);
            case SLASH -> operator(ProgramNode.BinaryOperator.DIV, 10);
            default -> null;
        };
    }

    private static Operator operator(ProgramNode.BinaryOperator operator, int precedence) {
        return new Operator(OpKind.BINARY, operator, precedence);
    }

    private static final int PREC_CONDITIONAL = 4;
    private static final int PREC_PREFIX = 11;

    private enum OpKind {
        BINARY, COALESCE, ASSIGN, ARROW
    }

    private record Operator(OpKind kind, ProgramNode.BinaryOperator binary, int precedence) {
    }

    record Result(List<ProgramNode> roots, List<MolangFrontend.ReferencedSymbol> references,
        List<MolangFrontend.SourceFailure> failures, int tokenCount, int nodeCount, int maximumDepth, int localCount) {
    }

}
