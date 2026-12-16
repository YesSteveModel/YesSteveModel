package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import dev.semaweave.compilation.CompilerOptions;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import dev.semaweave.ProgramKey;
import dev.semaweave.ProgramId;
import dev.semaweave.SymbolKey;
import dev.semaweave.compilation.LocalCallRecovery;
import dev.semaweave.compilation.SemanticFailureReason;
import dev.semaweave.program.ReadOnlyBytes;
import java.util.List;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ExpressionWarningTest {
    @Test
    void coldAndWarmPreparationRetainWarningsAndOnlyTraceTheCurrentPathWhenEnabled(@TempDir Path root)
        throws Exception {
        var host = ExpressionHost.create(HostAvailability.none());
        var scope = RuntimeTrace.client();
        var enabled = scope.setting(TraceCategory.ANIMATION);
        var frontend = new MolangFrontend();
        var broken = EncodedProgramMapper.toProto(frontend.compile("v.x=1; break; return 3;",
            MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/bad")).program());
        var optional = EncodedProgramMapper.toProto(frontend.compile("ctrl.parcool_state ?? 1",
            MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/missing")).program());
        var clips = AnimationFileProto.newBuilder();
        for (var name : List.of("one", "two", "optional"))
            clips.addAnimations(AnimationProto.newBuilder().setName(name).setLength(1)
                .setBlendWeight(
                    ExpressionValueProto.newBuilder().setProgram(name.equals("optional") ? optional : broken).build())
                .build());
        var definition = ModelDataProto.newBuilder().putAnimationFiles("main", clips.build()).build();
        try (var capture = new TraceTestScope(); var cache = new AtomicSharedCache(root)) {
            var artifacts = new ExpressionArtifactStore(root, cache);
            var factory = new RenderTargetExpressionModuleFactory(artifacts, new AnimationInputStore(root, cache), host,
                new ExpressionEngineMetrics());
            List<ExpressionWarning> baseline = null;
            for (int index = 0; index < 3; index++) {
                scope.set(TraceCategory.ANIMATION, index != 0);
                var path = "models/fox-" + index + ".ysm";
                if (index == 2) {
                    artifacts.awaitPersistence();
                    artifacts.clearMemory();
                }
                try (var module = factory.createSet(() -> false, new Hash256(new byte[Hash256.SIZE]), "player",
                    ExpressionSet.MAIN, host.expressionBinding(), definition, null, null, new byte[0],
                    ModelResourcePurpose.FULL, CompilerOptions.DEFAULT, null, null, path)) {
                    assertEquals(List.of(ExpressionArtifactStore.Source.COLD, ExpressionArtifactStore.Source.MEMORY,
                        ExpressionArtifactStore.Source.DISK).get(index), module.source());
                    var warnings = module.statementWarnings();
                    assertEquals(2, warnings.size());
                    assertNotEquals(warnings.get(0).programKey(), warnings.get(1).programKey());
                    assertNotEquals(warnings.get(0).sourceLocation(), warnings.get(1).sourceLocation());
                    assertTrue(warnings.stream().allMatch(
                        w -> w.nodePath().equals("r1") && w.reason() == SemanticFailureReason.INVALID_CONTROL));
                    if (index == 0)
                        baseline = warnings;
                    else
                        assertEquals(baseline, warnings);
                    assertEquals(1, module.localRecoveries().size());
                    assertEquals("ctrl:parcool_state", module.localRecoveries().get(0).callee().canonical());
                    if (index == 0) {
                        assertTrue(capture.events().stream()
                            .noneMatch(e -> e.getMessage().getFormattedMessage().contains(path)));
                        continue;
                    }
                    var logged = capture.events().stream().filter(e -> e.getLevel() == Level.ERROR)
                        .map(e -> e.getMessage().getFormattedMessage()).filter(text -> text.contains(path)).toList();
                    assertEquals(2, logged.size(), logged::toString);
                    for (var warning : warnings)
                        assertTrue(logged.stream().anyMatch(text -> text.contains(warning.sourceLocation())
                            && text.contains(warning.detail()) && !text.contains("node=")), logged::toString);
                    assertEquals(1,
                        capture.events().stream().filter(e -> e.getLevel() == Level.INFO)
                            .filter(e -> e.getMessage().getFormattedMessage()
                                .endsWith("Missing Molang symbol in " + path + ": ctrl:parcool_state"))
                            .count());
                }
            }
        } finally {
            scope.set(TraceCategory.ANIMATION, enabled);
        }
    }

    @Test
    void missingSymbolsAreReportedOncePerInstallationAndArityErrorsKeepTheirArguments() {
        try (var capture = new TraceTestScope()) {
            var key = new ProgramKey(ReadOnlyBytes.copyOf(new byte[] {1}));
            var symbol = new SymbolKey("ysm:play_sound");
            var first = new LocalCallRecovery(new ProgramId(0), key, "r0/1", symbol, LocalCallRecovery.Reason.MISSING,
                -1, -1, 0);
            var second = new LocalCallRecovery(new ProgramId(1), key, "r0/2", symbol, LocalCallRecovery.Reason.MISSING,
                -1, -1, 2);
            var arity = new LocalCallRecovery(new ProgramId(1), key, "r0/3", new SymbolKey("ysm:bone_glow"),
                LocalCallRecovery.Reason.ARITY, 1, 2, 3);
            var scope = capture.client();
            Runnable report = () -> ExpressionWarning.report(scope, "models/fox.ysm", ExpressionSet.MAIN, List.of(),
                List.of(first, second, arity));
            scope.panelTarget(new com.elfmcys.ysm.diagnostics.TraceSubject());
            report.run();
            assertTrue(capture.events().isEmpty());
            scope.set(TraceCategory.ANIMATION, true);
            scope.setDisplay((time, level, source, content) -> {
                throw new IllegalStateException("HUD unavailable");
            });
            report.run();
            assertEquals(2, capture.events().size());
            assertEquals(Level.INFO, capture.events().get(0).getLevel());
            assertTrue(capture.events().get(0).getMessage().getFormattedMessage()
                .endsWith("Missing Molang symbol in models/fox.ysm: ysm:play_sound"));
            assertEquals(Level.INFO, capture.events().get(1).getLevel());
            var line = capture.events().get(1).getMessage().getFormattedMessage();
            assertTrue(line.contains("ysm:bone_glow") && line.contains("models/fox.ysm") && line.contains("3 arguments")
                && line.contains("1..2"), line);
        }
    }

}
