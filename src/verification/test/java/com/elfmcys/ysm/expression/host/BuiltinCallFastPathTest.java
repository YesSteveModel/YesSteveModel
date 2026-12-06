package com.elfmcys.ysm.expression.host;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.builtin.LivingBuiltins;
import com.elfmcys.ysm.expression.host.builtin.ModelBuiltins;
import dev.semaweave.*;
import dev.semaweave.backend.janino.JaninoJavaCompilerBackend;
import dev.semaweave.compilation.*;
import dev.semaweave.program.*;
import dev.semaweave.registry.FunctionCallShape;
import dev.semaweave.registry.JavaMemberBinding;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static org.junit.jupiter.api.Assertions.*;

final class BuiltinCallFastPathTest {
    @Test
    void generatedCallsAndBuiltinBodiesUseFixedCarriersWithoutTailArrays() throws Exception {
        ComponentScopeTest.initializeMinecraftEntityClasses();
        var host = ExpressionHost.create(HostAvailability.none());
        var expected = new HashSet<String>();
        var fixed = new ArrayList<String>();
        var fallback = new ArrayList<String>();
        for (String name : List.of("first_order", "second_order")) {
            for (int argc = 2; argc <= 5; argc++) {
                fixed.add("ysm." + name + "('spring',2" + ",1".repeat(argc - 2) + ")");
                expected.add(signature(findFixedMethod(host, "ysm:" + name, argc)));
            }
            fallback.add("ysm." + name + "('spring',2,1,1,1,17)");
        }
        for (String name : List.of("is_item_name_any", "equipped_item_all_tags", "equipped_item_any_tag")) {
            fixed.add("q." + name + "('MAINHAND','stick')?1:0");
            fixed.add("q." + name + "('mainhand','stick',null)?1:0");
            expected.add(signature(findFixedMethod(host, "query:" + name, 2)));
            expected.add(signature(findFixedMethod(host, "query:" + name, 3)));
            fallback.add("q." + name + "('mainhand','stick','stone','dirt')?1:0");
        }

        var fixedCalls = new HashSet<String>();
        int fallbackCalls = 0;
        for (var method : compiled(host, fixed)) {
            var calls = builtinCalls(method);
            if (calls.isEmpty())
                continue;
            assertFalse(allocatesArray(method), method.name);
            fixedCalls.addAll(calls);
        }
        for (var method : compiled(host, fallback)) {
            var calls = builtinCalls(method);
            if (calls.isEmpty())
                continue;
            assertTrue(allocatesArray(method), method.name);
            fallbackCalls += calls.size();
        }
        assertEquals(expected, fixedCalls);
        assertEquals(fallback.size(), fallbackCalls);
        assertBodiesHaveNoArrays(ModelBuiltins.class, Set.of("firstOrder", "secondOrder", "physics"));
        assertBodiesHaveNoArrays(LivingBuiltins.class, Set.of("isItemNameAny", "equippedItemAllTags",
            "equippedItemAnyTag", "itemNames", "equippedTags", "itemMatches", "tagMatches"));
    }

    private static JavaMemberBinding findFixedMethod(ExpressionHost host, String symbol, int argc) {
        return host.registry().function(new SymbolKey(symbol)).orElseThrow().methods().stream()
            .filter(method -> method.callShape() == FunctionCallShape.FIXED && method.minArgs() == argc).findFirst()
            .orElseThrow().method();
    }

    private static String signature(JavaMemberBinding method) {
        return method.owner().getName().replace('.', '/') + '.' + method.methodName()
            + method.methodType().toMethodDescriptorString();
    }

    private static List<String> builtinCalls(MethodNode method) {
        var calls = new ArrayList<String>();
        for (var instruction : method.instructions)
            if (instruction instanceof MethodInsnNode call && (call.owner.endsWith("/ModelBuiltinsMolangBindings")
                || call.owner.endsWith("/LivingBuiltinsMolangBindings")))
                calls.add(call.owner + '.' + call.name + call.desc);
        return calls;
    }

    private static List<MethodNode> compiled(ExpressionHost host, List<String> expressions) throws Exception {
        var hash = ExpressionIdentityHash.SHA_256;
        var unit = CompilationUnit.builder(host.compilationPolicy(), PortableProgramCodecs.v1(), hash);
        var frontend = new MolangFrontend();
        for (int i = 0; i < expressions.size(); i++) {
            var location = "builtin-fast-path/" + i;
            var program = frontend.compile(expressions.get(i), MolangFrontend.SourceMode.EXPRESSION,
                new MolangFrontend.SourceLocation(location)).program();
            unit.addProgram(new ProgramSource(new ProgramKey(ReadOnlyBytes.copyOf(new byte[] {(byte)i})), program,
                new TopLevelEntrySignature(ProgramShape.F32, new EntryResult.Value(BuiltinType.F32), List.of(),
                    List.of()),
                Optional.empty(), new DiagnosticLocation(location)));
        }
        var artifact = new DefaultExpressionAotCompiler<MolangContext>(new JaninoJavaCompilerBackend()).compile(
            TaskContext.NONE, unit.build(), host.hostAbi(), host.registry(), CompilerOptions.DEFAULT,
            host.expressionBinding().bindingPlan(), hash);
        var methods = new ArrayList<MethodNode>();
        for (var bytes : artifact.classes().values()) {
            var node = new ClassNode();
            new ClassReader(bytes.toByteArray()).accept(node, 0);
            methods.addAll(node.methods);
        }
        return methods;
    }

    private static void assertBodiesHaveNoArrays(Class<?> owner, Set<String> names) throws IOException {
        try (var bytes = owner.getResourceAsStream('/' + owner.getName().replace('.', '/') + ".class")) {
            assertNotNull(bytes);
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            var inspected = new HashSet<String>();
            for (var method : node.methods) {
                if (names.contains(method.name) && (method.access & Opcodes.ACC_VARARGS) == 0) {
                    assertFalse(allocatesArray(method), method.name + method.desc);
                    inspected.add(method.name);
                }
            }
            assertEquals(names, inspected);
        }
    }

    private static boolean allocatesArray(MethodNode method) {
        for (var instruction : method.instructions) {
            int opcode = instruction.getOpcode();
            if (opcode == Opcodes.NEWARRAY || opcode == Opcodes.ANEWARRAY || opcode == Opcodes.MULTIANEWARRAY)
                return true;
        }
        return false;
    }
}
