package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.entity.EffectSessionState;
import com.elfmcys.ysm.client.entity.EffectSettings;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore.Source;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelHashCanonicalizer;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import dev.semaweave.RoamingRole;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.elfmcys.ysm.model.resource.client.render.PhysicsProgramBindingTest.INPUTS;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
@ExtendWith({NativeLibraryExtension.class, DerivedStorageTestScope.class})
class IdentityEffectTargetIntegrationTest {
    @TempDir
    Path root;

    @BeforeAll
    static void initializeHost() {
        RenderTargetPreparationFixture.initializeHost();
    }

    private enum Change {
        ORIGINAL, FRAGMENT, FLOW, ORDER
    }

    private record Asset(Change change, ModelId id, Path path) {
    }

    private static final String FIRST = """
        {"name":"leftValue","type":"FLOAT","dynamic":"13"}
        """;
    private static final String SECOND = """
        {"name":"rightValue","type":"FLOAT","dynamic":"29"}
        """;

    private Asset compile(Path raw, Change change, boolean named) throws Exception {
        var parameters = change == Change.ORDER ? SECOND + "," + FIRST : FIRST + "," + SECOND;
        Files.writeString(raw.resolve("effects.json"), """
            {"textures":{"flow":"flow.png"},"effects":[
              {"name":"warp","distortion":{"bones":["base"],"flow_texture_key":"flow","effect_scale":1}},
              {"name":"coat","active":"1","geometry":{"bones":["base"],"route":"OVERLAY",
                "fragment":"coat.frag","parameters":[%s],
                "textures":[{"slot":0,"key":"flow","wrap":"CLAMP","filter":"NEAREST","color_space":"DATA"}]}}]}
            """.formatted(parameters));
        var blue = change == Change.FRAGMENT ? "0.875" : "0.125";
        Files.writeString(raw.resolve("coat.frag"),
            "void ysm_fragment(out vec4 c){c=vec4(leftValue,rightValue," + blue + ",ysm_sample_tex0(vec2(0.5)).g);}");
        var image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, change == Change.FLOW ? 0xff119944 : 0xff115544);
        assertTrue(ImageIO.write(image, "png", raw.resolve("flow.png").toFile()));
        var hash = new ModelHashCanonicalizer();
        hash.add("manifest", "ysm.json", Files.readAllBytes(raw.resolve("ysm.json")));
        hash.add("model", "geo.json", Files.readAllBytes(raw.resolve("geo.json")));
        hash.add("texture", "skin.png", Files.readAllBytes(raw.resolve("skin.png")));
        hash.add("effects", "effects.json", Files.readAllBytes(raw.resolve("effects.json")));
        hash.add("effects/shader", "coat.frag", Files.readAllBytes(raw.resolve("coat.frag")));
        hash.add("effects/texture", "flow.png", Files.readAllBytes(raw.resolve("flow.png")));
        var expected = named ? ModelId.parse("test/one") : ModelId.fromHash(new Hash256(hash.aggregate()));
        try (var dir = new Directory(raw); var frozen = ModelParser.capture(dir)) {
            assertEquals(expected, ModelParser.scanModelHash(dir));
            assertEquals(expected, frozen.modelId());
            var result = ModelParser.compile(frozen.data().asVirtualFileSystem(), root.resolve(change.name()),
                DefaultAnimationFilter.keepAll());
            assertEquals(expected, result.modelHash());
            return new Asset(change, expected, result.stagedContainer());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eachSourceChangeReachesTheCurrentTargetAndItsWarmReload(boolean named) throws Exception {
        var raw = SamplingEffectTargetIntegrationTest.raw(root);
        var manifest = raw.resolve("ysm.json");
        if (named)
            Files.writeString(manifest,
                "{\"owner\":\"test\",\"name\":\"one\"," + Files.readString(manifest).substring(1));
        var ids = new HashSet<ModelId>();
        var assets = new java.util.ArrayList<Asset>();
        for (var change : Change.values()) {
            var asset = compile(raw, change, named);
            ids.add(asset.id());
            assets.add(asset);
        }
        assertEquals(named ? 1 : 4, ids.size());
        var cold = new java.util.ArrayList<String>();
        for (var source : List.of(Source.COLD, Source.DISK)) {
            try (var fixture = new RenderTargetPreparationFixture(Files.createDirectory(root.resolve(source.name())),
                root.resolve("cache"))) {
                PhysicsTargetIntegrationTest.publishDefaults(fixture);
                for (var asset : assets) {
                    var key = check(fixture, asset, source);
                    if (source == Source.COLD)
                        cold.add(key);
                    else
                        assertEquals(cold.get(asset.change().ordinal()), key);
                }
                DerivedStorageTestScope.drain();
            }
        }
        assertNotEquals(cold.get(0), cold.get(1));
        assertEquals(cold.get(0), cold.get(2));
        assertNotEquals(cold.get(0), cold.get(3));
    }

    private static String check(RenderTargetPreparationFixture fixture, Asset asset, Source source) throws Exception {
        var name = asset.change().name();
        Files.copy(asset.path(), fixture.root.resolve(name + ".mxc"));
        var content = fixture.open(name);
        try (var lease = fixture.acquire(content, "skin", ModelResourcePurpose.FULL, fixture.loader.bakeProfile(),
            false, EffectTargetIntegrationTest.effectsBinding(fixture)); var runtime = new EntityExpressionRuntime()) {
            var target = fixture.ready(lease);
            assertEquals(asset.id(), target.modelHash());
            assertEquals(source, target.animationStore().source(), name);
            var entry = target.effects().plan().entries().get(1);
            boolean reversed = asset.change() == Change.ORDER;
            assertEquals(reversed ? "rightValue" : "leftValue", entry.parameters().get(0).name());
            var prepared = entry.passes().get(0).prepared();
            assertEquals(List.of(0, 4), prepared.offsets());
            var program = prepared.programs().get(0);
            var fragment = new String(program.assembleVariant().fragment(), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(fragment.contains(asset.change() == Change.FRAGMENT ? "0.875" : "0.125"));
            var images = target.effectResources().images();
            assertEquals(images.bindings(0), images.bindings(1));
            try (var image = images.bindings(0).get(0).image().source.open(); var pixels = image.decodeToBuffer()) {
                assertEquals(asset.change() == Change.FLOW ? 0x99 : 0x55, pixels.nio().get(1) & 255);
            }
            runtime.replace(target.animationStore(), TestComponentHolders.linkageScope(), RoamingRole.PRODUCER);
            var state = new EffectSessionState(target.effects(), true, 1);
            state.configure(EffectSettings.defaults(true), true);
            runtime.update(INPUTS, evaluation -> {
                state.sample(evaluation, 0, 0, 0, 0);
                return null;
            });
            state.commit();
            var words = state.snapshot().instances().get(0).parameters();
            assertEquals(reversed ? 29 : 13, Float.intBitsToFloat(words[0]));
            assertEquals(reversed ? 13 : 29, Float.intBitsToFloat(words[1]));
            return program.digest;
        }
    }
}
