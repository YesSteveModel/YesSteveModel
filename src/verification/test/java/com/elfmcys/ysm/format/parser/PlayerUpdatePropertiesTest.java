package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.schema.model.ModelOriginVersion;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoUtil;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.google.protobuf.DynamicMessage;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import us.hebi.quickbuf.ProtoSource;

import static com.elfmcys.ysm.testutil.ProtobufJavaOracle.field;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerUpdatePropertiesTest {
    private static final String EXTRA = "individual_extra_player_update";
    private static final String SHADOW = "individual_shadow_player_update";
    private static final List<Optional<Boolean>> VALUES =
        List.of(Optional.empty(), Optional.of(false), Optional.of(true));

    @ParameterizedTest
    @ValueSource(strings = {"null", "0", "1", "\"false\"", "\"true\"", "{}", "[]"})
    void rejectsCoercionDuringSourceCapture(String value, @TempDir Path root) throws IOException {
        for (var key : List.of(EXTRA, SHADOW)) {
            Files.writeString(root.resolve("ysm.json"), """
                {"properties":{"%s":%s}}
                """.formatted(key, value));
            try (var input = new Directory(root)) {
                var failure = assertThrows(JsonSyntaxException.class, () -> ModelParser.capture(input));
                assertTrue(failure.getMessage().contains("properties." + key), failure.getMessage());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"2.6.5,true", "3.0.0,false", "3.0.0-rc.1,false", "4.0.0,false", "'',false", "2..5,false"})
    void preservesPresenceAndResolvesEachOptionOnTheReceivingModel(String version, boolean fallback, @TempDir Path root)
        throws IOException {
        for (var physics : List.of(false, true)) {
            for (var extra : VALUES) {
                for (var shadow : VALUES) {
                    var dir = Files.createDirectory(root.resolve(physics + "-" + extra + "-" + shadow));
                    roundTrip(dir, version, fallback, physics, extra, shadow);
                }
            }
        }
    }

    private static void roundTrip(Path dir, String version, boolean fallback, boolean physics, Optional<Boolean> extra,
        Optional<Boolean> shadow) throws IOException {
        var origin = version.isEmpty() ? ModelOriginVersion.CURRENT_RELEASE : version;
        var source = open(compile(dir, version, physics, extra, shadow));
        try (var preview = TestPreviews.blank()) {
            check(source, origin, physics, extra, shadow, fallback);
            ModelExporter.export(source, preview, dir.resolve("export.ysm"), null);
            writeIndependent(source, dir.resolve("direct.mxc"), version, extra, shadow);
        } finally {
            source.representation().close();
        }
        Files.move(dir.resolve("raw"), dir.resolve("offline"));
        for (var file : List.of("export.ysm", "direct.mxc")) {
            var reopened = open(dir.resolve(file));
            try {
                check(reopened, file.equals("export.ysm") ? origin : version, physics, extra, shadow, fallback);
            } finally {
                reopened.representation().close();
            }
        }
    }

    private static void check(ManagedContainer source, String origin, boolean physics, Optional<Boolean> extra,
        Optional<Boolean> shadow, boolean fallback) throws IOException {
        var view = source.modelFile();
        assertEquals(physics,
            view.getPlayer().readDefinition(() -> false, source.chunks()).physics().containsKey("main"));
        var properties = view.getManifest().info().properties();
        assertEquals("test/display", properties.modelId());
        assertEquals(origin, properties.originVer());
        assertEquals(extra, properties.individualExtraPlayerUpdate());
        assertEquals(shadow, properties.individualShadowPlayerUpdate());
        assertEquals(extra.orElse(fallback), view.getMetadata().individualExtraPlayerUpdate());
        assertEquals(shadow.orElse(fallback), view.getMetadata().individualShadowPlayerUpdate());
    }

    private static ManagedContainer open(Path file) throws IOException {
        return ManagedContainer.openDirect(file, new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("display")));
    }

    private static Path compile(Path dir, String version, boolean physics, Optional<Boolean> extra,
        Optional<Boolean> shadow) throws IOException {
        var raw = Files.createDirectory(dir.resolve("raw"));
        var properties = new JsonObject();
        if (!version.isEmpty())
            properties.addProperty("origin_ver", version);
        extra.ifPresent(value -> properties.addProperty(EXTRA, value));
        shadow.ifPresent(value -> properties.addProperty(SHADOW, value));
        Files.writeString(raw.resolve("ysm.json"), """
            {"owner":"test","name":"display","properties":%s,
             "files":{"player":{"model":{"main":"main.json","arm":"arm.json"},"texture":["skin.png"]%s}}}
            """.formatted(properties, physics ? ",\"physics\":\"physics.json\"" : ""));
        for (var file : List.of("main.json", "arm.json"))
            Files.writeString(raw.resolve(file), """
                {"minecraft:geometry":[{"bones":[{"name":"root"}]}]}
                """);
        try (var skin = TestPreviews.blank()) {
            Files.write(raw.resolve("skin.png"), skin.bytes());
        }
        if (physics)
            Files.writeString(raw.resolve("physics.json"), """
                {"colliders":[{"bone":"root","shape":{"type":"sphere","radius":0.25}}]}
                """);
        try (var input = new Directory(raw)) {
            return ModelParser.parse(input, dir.resolve("compiled"), DefaultAnimationFilter.keepAll());
        }
    }

    private static void writeIndependent(ManagedContainer source, Path path, String version, Optional<Boolean> extra,
        Optional<Boolean> shadow) throws IOException {
        var view = source.modelFile();
        var manifest = ProtobufJavaOracle
            .parse("mixel.manifest.Manifest", ProtoUtil.serializeToArray(view.getManifest())).toBuilder();
        var infoField = field(manifest.getDescriptorForType(), "info");
        var info = ((DynamicMessage)manifest.getField(infoField)).toBuilder();
        var propsField = field(info.getDescriptorForType(), "properties");
        var type = propsField.getMessageType();
        assertEquals(4, field(type, EXTRA).getNumber());
        assertEquals(5, field(type, SHADOW).getNumber());
        var props = DynamicMessage.newBuilder(type).setField(field(type, "model_id"), "test/display")
            .setField(field(type, "free"), true);
        if (!version.isEmpty())
            props.setField(field(type, "origin_ver"), version);
        extra.ifPresent(value -> props.setField(field(type, EXTRA), value));
        shadow.ifPresent(value -> props.setField(field(type, SHADOW), value));
        var bytes =
            manifest.setField(infoField, info.setField(propsField, props.build()).build()).build().toByteArray();
        var header = ManifestProto.parseFrom(ProtoSource.newInstance(bytes));
        try (var data = ArrayBuffer.move(bytes); var writer = new ModelFileWriter();
            var output = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            writer.setManifestExact(header, data);
            for (var chunk : view.getFileView().getAssetView().getChunkTable().values()) {
                if (!chunk.type().equals(AssetContainerConstant.VERIFICATION_CHUNK_TYPE)
                    && !chunk.type().equals(ModelFileConstant.MANIFEST_CHUNK_NAME))
                    writer.addStoredChunk(chunk, source.chunks().readStoredVerified(chunk, BufferType.ARRAY));
            }
            writer.write(output);
        }
    }
}
