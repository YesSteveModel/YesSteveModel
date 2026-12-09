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
import com.elfmcys.ysm.diagnostics.TraceSubject;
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
    void coldAndWarmPreparationRetainBothSourceKeysAndRespectGlobalTracing(@TempDir Path root) throws Exception {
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
                byte[] bytes = new byte[Hash256.SIZE];
                bytes[0] = (byte)(index == 1 ? 1 : 0);
                if (index == 2) {
                    artifacts.awaitPersistence();
                    artifacts.clearMemory();
                }
                try (var module = factory.createSet(() -> false, new Hash256(bytes), "player", ExpressionSet.MAIN,
                    host.expressionBinding(), definition, null, null, new byte[0], ModelResourcePurpose.FULL,
                    CompilerOptions.DEFAULT)) {
                    assertEquals(index == 2 ? ExpressionArtifactStore.Source.DISK : ExpressionArtifactStore.Source.COLD,
                        module.source());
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
                    long logged =
                        capture.events().stream()
                            .filter(e -> e.getLevel() == Level.ERROR
                                && e.getMessage().getFormattedMessage().contains("node=r1 reason=INVALID_CONTROL"))
                            .count();
                    assertEquals(2L * index, logged);
                    long recovered =
                        capture.events().stream()
                            .filter(e -> e.getLevel() == Level.INFO
                                && e.getMessage().getFormattedMessage().contains("callee=ctrl:parcool_state"))
                            .count();
                    assertEquals(index, recovered);
                }
            }
        } finally {
            scope.set(TraceCategory.ANIMATION, enabled);
        }
    }

    @Test
    void localRecoveryIsInfoAndOmitsProgramAndNode() {
        try (var capture = new TraceTestScope()) {
            var scope = capture.client();
            var missing = new LocalCallRecovery(new ProgramId(0),
                new ProgramKey(ReadOnlyBytes.copyOf(new byte[] {1})), "r0/1", new SymbolKey("ysm:play_sound"),
                LocalCallRecovery.Reason.MISSING, -1, -1, 0);
            var arity = new LocalCallRecovery(new ProgramId(1),
                new ProgramKey(ReadOnlyBytes.copyOf(new byte[] {2})), "r0/2", new SymbolKey("ysm:bone_glow"),
                LocalCallRecovery.Reason.ARITY, 1, 2, 3);
            var container = new Hash256(new byte[Hash256.SIZE]);
            Runnable report = () -> ExpressionWarning.reportGlobalRecoveries(scope, container, "player",
                ExpressionSet.MAIN, List.of(missing, arity));
            report.run();
            assertTrue(capture.events().isEmpty());

            scope.set(TraceCategory.ANIMATION, true);
            report.run();
            assertEquals(2, capture.events().size());
            assertEquals(Level.INFO, capture.events().get(0).getLevel());
            var missingLine = capture.events().get(0).getMessage().getFormattedMessage();
            assertTrue(missingLine.contains("reason=MISSING") && missingLine.contains("callee=ysm:play_sound")
                && missingLine.contains("supplied=0") && missingLine.contains("detail=missing symbol ysm:play_sound"),
                missingLine);
            assertFalse(missingLine.contains("program="), missingLine);
            assertFalse(missingLine.contains("node="), missingLine);
            var arityLine = capture.events().get(1).getMessage().getFormattedMessage();
            assertTrue(arityLine.contains("reason=ARITY") && arityLine.contains("range=1..2")
                && arityLine.contains("supplied=3"), arityLine);

            scope.set(TraceCategory.ANIMATION, false);
            report.run();
            assertEquals(2, capture.events().size());
        }
    }

    @Test
    void globalAndSelectedPanelAdmissionAreIndependent() {
        try (var capture = new TraceTestScope()) {
            var scope = capture.client();
            var selected = new TraceSubject();
            var other = new TraceSubject();
            var warning = new ExpressionWarning(new ProgramKey(ReadOnlyBytes.copyOf(new byte[] {1})), "player/clip",
                "r1/0", SemanticFailureReason.INVALID_ASSIGNMENT, "not writable");
            Runnable prepare = () -> ExpressionWarning.reportGlobal(scope, new Hash256(new byte[Hash256.SIZE]),
                "player", ExpressionSet.MAIN, List.of(warning));
            prepare.run();
            scope.panelTarget(selected);
            assertTrue(scope.panelTracks(selected));
            assertFalse(scope.panelTracks(other));
            prepare.run();
            scope.set(TraceCategory.ANIMATION, false);
            assertFalse(scope.panelTracks(selected));
            prepare.run();
            assertTrue(capture.events().isEmpty());
            scope.set(TraceCategory.ANIMATION, true);
            prepare.run();
            assertEquals(1, capture.events().size());
            assertEquals(Level.ERROR, capture.events().get(0).getLevel());
            String text = capture.events().get(0).getMessage().getFormattedMessage();
            assertTrue(text.contains("player/clip") && text.contains("r1/0") && text.contains("INVALID_ASSIGNMENT"),
                text);
        }
    }
}
