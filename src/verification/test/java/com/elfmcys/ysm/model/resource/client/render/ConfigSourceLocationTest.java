package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.ExpressionWarning;
import com.elfmcys.ysm.expression.aot.ProgramBinding;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.frontend.MolangFrontend.SourceMode;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory.SemanticLocation;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.info.roulette.forms.ConfigActionRoute;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ConfigFormsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ConfigLabelProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ExtraAnimationButtonProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.elfmcys.ysm.util.ProtoUtil;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.compilation.SemanticFailureReason;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ConfigSourceLocationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void labelsWithCollidingDisplayPathsKeepTheirOwnWarnings(boolean gui, @TempDir Path root) throws Exception {
        var first = new ConfigActionRoute("b", 0);
        var second = new ConfigActionRoute("b/0/label/骨", 0);
        var firstLabel = "骨/0/label/x:%2F";
        var secondLabel = "x:%2F";
        var firstSource = "player/config/b/0/label/骨%2F0%2Flabel%2Fx:%252F:0";
        var secondSource = "player/config/b%2F0%2Flabel%2F骨/0/label/x:%252F:0";
        var settings = SettingsProto.newBuilder().addExtraAnimationButtons(button(first.buttonId(), firstLabel))
            .addExtraAnimationButtons(button(second.buttonId(), secondLabel)).build();
        var factory = GuiPlayerAnimationCacheTest.factory(root, new ExpressionEngineMetrics());
        var binding =
            gui ? factory.linkInterpreterBinding(factory.expressionBinding(CustomGuiPlayerEntity.FakePlayer.class))
                : factory.expressionBinding();
        try (
            var store = GuiPlayerAnimationCacheTest.initialize(factory.createStore(() -> false,
                GuiPlayerAnimationCacheTest.CONTAINER, "player", ExpressionSet.MAIN, binding,
                GuiPlayerAnimationCacheTest.definition(), null, settings, ProtoUtil.serializeToArray(settings),
                gui ? ModelResourcePurpose.GUI : ModelResourcePurpose.FULL, CompilerOptions.DEFAULT));
            var runtime = new EntityExpressionRuntime()) {
            GuiSegmentResidencyTest.install(runtime, store);
            var inputs = new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {});
            if (gui) {
                assertTrue(store.statementWarnings().isEmpty());
            } else {
                try (var preparation = store.prepare()) {
                    var firstRef = assertInstanceOf(ProgramBinding.Aot.class,
                        preparation.requireVoidProgram(label(first, firstLabel)).binding()).reference();
                    var secondRef = assertInstanceOf(ProgramBinding.Aot.class,
                        preparation.requireVoidProgram(label(second, secondLabel)).binding()).reference();
                    assertNotEquals(firstRef.sourceId(), secondRef.sourceId());
                    assertEquals(firstRef.entryId(), secondRef.entryId());
                }
            }

            runtime.executeConfigLabel(inputs, runtime.generation(), first, firstLabel, 0);
            assertEquals(1f, runtime.readConfigFloat(inputs, runtime.generation(), first));
            if (gui) {
                assertEquals(List.of(firstSource),
                    store.statementWarnings().stream().map(ExpressionWarning::sourceLocation).toList());
            }
            runtime.executeConfigLabel(inputs, runtime.generation(), second, secondLabel, 0);
            assertEquals(2f, runtime.readConfigFloat(inputs, runtime.generation(), second));
            runtime.executeConfigLabel(inputs, runtime.generation(), first, firstLabel, 0);
            assertEquals(3f, runtime.readConfigFloat(inputs, runtime.generation(), first));
            var warnings = store.statementWarnings();
            assertEquals(2, warnings.size());
            assertEquals(Set.of(firstSource, secondSource),
                Set.copyOf(warnings.stream().map(ExpressionWarning::sourceLocation).toList()));
            assertEquals(2, warnings.stream().map(ExpressionWarning::programKey).distinct().count());
            for (var warning : warnings) {
                assertEquals("r0", warning.nodePath());
                assertEquals(SemanticFailureReason.INVALID_CONTROL, warning.reason());
                assertEquals(gui ? "loop transfer outside a lexical loop" : "invalid loop control", warning.detail());
            }
        }
    }

    private static SemanticLocation label(ConfigActionRoute route, String name) {
        return new SemanticLocation("player", route.labelLocation(), ProgramRole.CONFIG_LABEL_ACTION,
            route.labelDiscriminator(name, 0));
    }

    private static ExtraAnimationButtonProto button(String id, String label) throws Exception {
        var form = ConfigFormsProto.newBuilder().setType("radio")
            .setReadProgram(program("v.mode", SourceMode.EXPRESSION))
            .setWriteProgram(program("v.mode=t.value", SourceMode.CONFIG_WRITE)).addLabels(ConfigLabelProto.newBuilder()
                .setName(label).setActionProgram(program("break; v.mode=v.mode+1;", SourceMode.INSTRUCTION)).build())
            .build();
        return ExtraAnimationButtonProto.newBuilder().setId(id).addConfigForms(form).build();
    }

    private static ProgramProto program(String source, SourceMode mode) throws Exception {
        return EncodedProgramMapper.toProto(
            new MolangFrontend().compile(source, mode, new MolangFrontend.SourceLocation("fixture")).program());
    }
}
