package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.ProgramNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrontendProgramsTest {
    private static final String LOCATION = "test/instructions";

    @Test
    void lowersSingleInvalidPersistentStatementToUnset() throws Exception {
        var failures = new ArrayList<MolangFrontend.SourceFailure>();
        var source = "q.value+";
        var actual = FrontendPrograms.compile(new MolangFrontend(), source, MolangFrontend.SourceMode.EXPRESSION,
            LOCATION, failures::add);

        assertEquals(List.of(new ProgramNode.Unset()), roots(actual));
        assertFailure(failures.get(0), 0, source.length());
        assertEquals(1, failures.size());
    }

    @Test
    void historicalInstructionsLowerOnlyFailedUnitsToNumericZero() throws Exception {
        var failures = new ArrayList<MolangFrontend.SourceFailure>();
        var frontend = new MolangFrontend();
        var bad = "v.before=1; v.bad=; v.after=2;";
        var noComments = "v.comment=3 // note";
        var unclosed = "v.bad=q.fn(\"x\";";
        var units = FrontendPrograms.compileInstructions(frontend,
            List.of("return 1;", bad, noComments, unclosed, "v.next=4;"), true, LOCATION, failures::add);

        assertEquals(5, units.size());
        assertInstanceOf(ProgramNode.Control.class, roots(units.get(0)).get(0));
        assertEquals(List.of(ProgramNode.F32.of(0)), roots(units.get(1)));
        assertEquals(List.of(ProgramNode.F32.of(0)), roots(units.get(2)));
        assertEquals(List.of(ProgramNode.F32.of(0)), roots(units.get(3)));
        assertEquals("next", writtenName(roots(units.get(4)).get(0)));
        assertEquals(3, failures.size());
        assertFailure(failures.get(0), 1, bad.indexOf("=;") + 1);
        assertFailure(failures.get(1), 2, noComments.lastIndexOf('/'));
        assertFailure(failures.get(2), 3, unclosed.indexOf('"'));
        assertTrue(FrontendPrograms.compileInstructions(frontend, List.of(), true, LOCATION, failures::add).isEmpty());
        assertTrue(FrontendPrograms.compileInstructions(frontend, List.of(), false, LOCATION, failures::add).isEmpty());
    }

    @Test
    void modernInstructionsKeepNestedRecoveryAndReturnInTheSameProgram() throws Exception {
        var frontend = new MolangFrontend();
        for (var condition : List.of("0", "1")) {
            var failures = new ArrayList<MolangFrontend.SourceFailure>();
            var bad = "  return v.bad = ;";
            var units = FrontendPrograms.compileInstructions(frontend,
                List.of(condition + " ? {", "v.before=1", bad, "v.after=2", "}", "return 7;", "v.last=3"), false,
                LOCATION, failures::add);

            assertEquals(1, units.size());
            var roots = roots(units.get(0));
            assertEquals(3, roots.size());
            var branch = assertInstanceOf(ProgramNode.Conditional.class, roots.get(0));
            var statements = assertInstanceOf(ProgramNode.Block.class, branch.ifTrue()).children();
            assertEquals(3, statements.size());
            assertEquals("before", writtenName(statements.get(0)));
            assertInstanceOf(ProgramNode.Unset.class, statements.get(1));
            assertEquals("after", writtenName(statements.get(2)));
            assertInstanceOf(ProgramNode.Control.class, roots.get(1));
            assertEquals("last", writtenName(roots.get(2)));
            assertEquals(1, failures.size());
            assertFailure(failures.get(0), 2, bad.indexOf(';'));
        }
    }

    @Test
    void modernInstructionsKeepOriginalLexicalBoundaries() throws Exception {
        var failures = new ArrayList<MolangFrontend.SourceFailure>();
        var bad = "v.bad = \"x;y\";";
        var units = FrontendPrograms.compileInstructions(
            new MolangFrontend(), List.of("[; ['section'; ]; 'intro'; v.a=1; 'end';",
                "v.str='a;b\nc';" + bad + "v.line=1 // note", "v.quote = ';\nv.lost=2;", "v.after=3;"),
            false, LOCATION, failures::add);

        var roots = roots(units.get(0));
        assertEquals(11, roots.size());
        assertEquals("a", writtenName(roots.get(4)));
        var stringWrite = assertInstanceOf(ProgramNode.Assignment.class, roots.get(6));
        assertEquals(new ProgramNode.StringLiteral("a;b\nc"), stringWrite.value());
        assertInstanceOf(ProgramNode.Unset.class, roots.get(7));
        assertEquals("line", writtenName(roots.get(8)));
        assertInstanceOf(ProgramNode.Unset.class, roots.get(9));
        assertEquals("after", writtenName(roots.get(10)));
        assertEquals(2, failures.size());
        assertFailure(failures.get(0), 1, "v.str='a;b\nc';".length() + bad.indexOf('"'));
        assertFailure(failures.get(1), 2, "v.quote = ".length());
    }

    @Test
    void recoverySkipsNestedSemicolonsAndResumesAtAnIndependentSegment() throws Exception {
        var failures = new ArrayList<MolangFrontend.SourceFailure>();
        var units = FrontendPrograms.compileInstructions(
            new MolangFrontend(), List.of("loop(1,{", "v.one=q.fn(1; v.discarded=2;); v.inSegment=3;",
                "v.two=q.fn(1; v.alsoDiscarded=4;", "v.nextSegment=5;", "});", "v.afterBlock=6;"),
            false, LOCATION, failures::add);

        var roots = roots(units.get(0));
        var loop = assertInstanceOf(ProgramNode.Loop.class, roots.get(0));
        var children = assertInstanceOf(ProgramNode.Block.class, loop.body()).children();
        assertEquals(4, children.size());
        assertInstanceOf(ProgramNode.Unset.class, children.get(0));
        assertEquals("insegment", writtenName(children.get(1)));
        assertInstanceOf(ProgramNode.Unset.class, children.get(2));
        assertEquals("nextsegment", writtenName(children.get(3)));
        assertEquals("afterblock", writtenName(roots.get(1)));
        assertEquals(2, failures.size());
        assertFailure(failures.get(0), 1, "v.one=q.fn(1".length());
        assertFailure(failures.get(1), 2, "v.two=q.fn".length());
    }

    private static List<ProgramNode> roots(ProgramProto proto) throws Exception {
        return EncodedProgramMapper.decode(proto, PortableProgramCodecs.v1()).program().roots();
    }

    private static String writtenName(ProgramNode node) {
        var assignment = assertInstanceOf(ProgramNode.Assignment.class, node);
        return assertInstanceOf(ProgramNode.Symbol.class, assignment.target()).ref().name();
    }

    private static void assertFailure(MolangFrontend.SourceFailure failure, int segment, int offset) {
        assertEquals(LOCATION, failure.location().value());
        assertEquals(segment, failure.segmentIndex());
        assertEquals(offset, failure.sourceOffset());
        assertTrue(!failure.detail().isBlank());
    }
}
