package com.elfmcys.ysm.expression.inventory;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.frontend.MolangNames;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.ProgramNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class ModelProgramPreparationTest {
    private static final String PREFIX = "fallback/" + "a".repeat(64) + "/player/main/";
    private final MolangFrontend frontend = new MolangFrontend();

    @Test
    void onePreparationRetainsLocationsAndFormalRolesForEverySetAndTarget() throws Exception {
        var animation = animation("idle", "7");
        var source = ModelDataProto.newBuilder().putAnimationFiles("main", file(animation)).build();
        var strings = StringDataProto.newBuilder().addUserFunctions(function("local", "13")).build();
        for (var target : List.of("player", "projectile", "vehicle")) {
            for (var set : ExpressionSet.values()) {
                var prepared =
                    ModelProgramInventory.prepare(target, set, source, strings, null, MolangEventCatalog.production());
                assertEquals(2, prepared.locations().size());
                var inventory = prepared.collect();
                assertEquals(2, inventory.programs().size());
                assertEquals(2, inventory.counts().candidates());
                for (var binding : inventory.bindings()) {
                    assertEquals(target, binding.location().targetId());
                    assertEquals(set, binding.location().set());
                    assertEquals(binding.source().key(), prepared.locations().stream()
                        .filter(value -> value.location().equals(binding.location())).findFirst().orElseThrow().key());
                    var root = assertInstanceOf(ProgramNode.F32.class,
                        PortableProgramCodecs.v1().decode(binding.source().program()).roots().get(0));
                    assertEquals(binding.location().role() == ProgramRole.USER_FUNCTION ? 13F : 7F,
                        Float.intBitsToFloat(root.rawBits()));
                }
            }
        }
    }

    @Test
    void defaultSubsetRetainsOriginAndInputChangesUseCurrentPrograms() throws Exception {
        var idle = animation("idle", "7");
        var functions = StringDataProto.newBuilder().addUserFunctions(function("common", "11")).build();
        var empty = ModelDataProto.newBuilder().build();
        var subset = empty.toBuilder().putAnimationFiles("main", file(idle)).build();
        var id = Hash256.parse("a".repeat(64));
        var borrowed =
            new DefaultAnimationRuntime.Source(id, "player", ExpressionSet.MAIN, subset, functions).borrowed();
        var prepared = ModelProgramInventory.prepare("projectile", ExpressionSet.FP_ARM, empty, null, null,
            MolangEventCatalog.production(), borrowed);
        var inventory = prepared.collect();
        assertEquals(2, inventory.programs().size());
        assertTrue(inventory.bindings().stream().allMatch(value -> value.location().borrowed()
            && value.location().location().contains(PREFIX) && value.location().targetId().equals("projectile")));
        assertTrue(inventory.manifest().stream()
            .anyMatch(value -> value.location().equals("projectile/animation/" + PREFIX + "main/idle/blend-weight")));
        assertTrue(inventory.manifest().stream().noneMatch(value -> value.location().contains("/world/")));

        var changed = empty.toBuilder().putAnimationFiles("main", file(animation("idle", "29"))).build();
        var changedSource =
            new DefaultAnimationRuntime.Source(id, "player", ExpressionSet.MAIN, changed, functions).borrowed();
        var changedPrepared = ModelProgramInventory.prepare("projectile", ExpressionSet.FP_ARM, empty, null, null,
            MolangEventCatalog.production(), changedSource);
        var sample = changedPrepared.collect().bindings().stream()
            .filter(value -> value.location().role() == ProgramRole.ANIMATION_SAMPLE).findFirst().orElseThrow();
        assertEquals(29F, Float.intBitsToFloat(assertInstanceOf(ProgramNode.F32.class,
            PortableProgramCodecs.v1().decode(sample.source().program()).roots().get(0)).rawBits()));
    }

    @ParameterizedTest
    @CsvSource({"player,player/", "projectile/0000,projectile%2F0000", "vehicle/0000,vehicle%2F0000",
        "target%2F@set,target/@set"})
    void manifestKeepsLocalNamesDistinctFromBorrowedNamespaces(String targetId, String otherTarget) throws Exception {
        var containerId = Hash256.parse("a".repeat(64));
        var namespace = BorrowedFunctionNames.namespace(containerId, targetId, ExpressionSet.MAIN);
        assertNotEquals(namespace, BorrowedFunctionNames.namespace(containerId, otherTarget, ExpressionSet.MAIN));
        var animation = animation("idle", "fn.common()");
        var functions = StringDataProto.newBuilder().addUserFunctions(function("common", "11")).build();
        var source = ModelDataProto.newBuilder().putAnimationFiles("main", file(animation)).build();
        var borrowed =
            new DefaultAnimationRuntime.Source(containerId, targetId, ExpressionSet.MAIN, source, functions).borrowed();
        var local = ModelDataProto.newBuilder().putAnimationFiles(namespace + "main", file(animation)).build();
        var localFunctions = StringDataProto.newBuilder()
            .addUserFunctions(function("common", "41"), function(namespace + "common", "73")).build();
        var prepared = ModelProgramInventory.prepare("player", ExpressionSet.MAIN, local, localFunctions, null,
            MolangEventCatalog.production(), borrowed);
        var inventory = prepared.collect();
        var samples =
            inventory.manifest().stream().filter(value -> value.role() == ProgramRole.ANIMATION_SAMPLE).toList();
        assertEquals(2, samples.size());
        var borrowedLocation = "player/animation/" + namespace + "main/idle/blend-weight";
        var borrowedSample =
            samples.stream().filter(sample -> sample.location().equals(borrowedLocation)).findFirst().orElseThrow();
        var localSample =
            samples.stream().filter(sample -> !sample.location().equals(borrowedLocation)).findFirst().orElseThrow();
        assertNotEquals(localSample.keyHex(), borrowedSample.keyHex());
        assertTrue(localSample.location().startsWith("player/animation/fallback%2F"));
        assertTrue(borrowedSample.referencedSymbols().stream()
            .anyMatch(name -> name.contains(MolangNames.borrowedUserFunctionSymbol(namespace + "common"))));
        assertTrue(
            localSample.referencedSymbols().stream().anyMatch(name -> name.contains("ysm.user-function:common:")));
    }

    private AnimationProto animation(String name, String source) throws Exception {
        return AnimationProto.newBuilder().setName(name)
            .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(program(source)).build()).build();
    }

    private static AnimationFileProto file(AnimationProto... animations) {
        var result = AnimationFileProto.newBuilder();
        for (var animation : animations)
            result.addAnimations(animation);
        return result.build();
    }

    private UserFunctionProto function(String name, String source) throws Exception {
        return UserFunctionProto.newBuilder().setName(name).setBody(program(source)).build();
    }

    private ProgramProto program(String source) throws Exception {
        return EncodedProgramMapper.toProto(frontend.compile(source, MolangFrontend.SourceMode.EXPRESSION,
            new MolangFrontend.SourceLocation("source-preparation-test")).program());
    }
}
