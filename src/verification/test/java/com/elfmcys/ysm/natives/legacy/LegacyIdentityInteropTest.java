package com.elfmcys.ysm.natives.legacy;

import com.elfmcys.ysm.format.container.AssetContainerReader;
import com.elfmcys.ysm.format.container.InlineChunkReader;
import com.elfmcys.ysm.format.schema.file.AssetFileView;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileIdentityReader;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.schema.model.ModelOriginVersion;
import com.elfmcys.ysm.format.schema.model.views.ModelInfoView;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyIdentityInteropTest {
    @ParameterizedTest
    @CsvSource({"0,false", "17,false", "18,false", "19,true", "26,true", "27,true"})
    void projectedOriginReachesBakingAndHandLoop(int level, boolean fileLoop, @TempDir Path temporary)
        throws Exception {
        final ManifestProto nativeManifest;
        try (var input = getClass().getResourceAsStream("/format/native-legacy-manifest.pb")) {
            assertNotNull(input);
            nativeManifest = ManifestProto.parseFrom(input.readAllBytes());
        }
        var expected = ModelId.parse("hash:000102030405060708090a0b0c0d0e0f00000000000000000000000000000000");
        assertEquals(expected.toString(), nativeManifest.info().properties().modelId());
        // Exercise the original native vector unchanged alongside the version boundaries.
        var projected = nativeManifest;
        if (level != 0) {
            var info = nativeManifest.info();
            var properties = info.properties().toBuilder().setOriginVer(Integer.toString(level)).build();
            projected = nativeManifest.toBuilder().setInfo(info.toBuilder().setProperties(properties).build()).build();
        }
        var manifest = new LegacyFormalModelMapper().manifest(projected);
        assertEquals(ModelOriginVersion.toModVersion(level), manifest.info().properties().originVer());
        assertFalse(manifest.info().properties().hasIndividualExtraPlayerUpdate());
        assertFalse(manifest.info().properties().hasIndividualShadowPlayerUpdate());
        var file = temporary.resolve("native-manifest.mxc");
        try (var writer = new ModelFileWriter();
            var output = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            writer.setManifest(manifest);
            writer.write(output);
        }
        try (var input = FileChannel.open(file)) {
            var preamble = AssetContainerReader.read(input);
            var chunk = ModelFileView.requireMetadataLayout(preamble);
            var restored = ManifestProto.parseFrom(InlineChunkReader.readPayloadBytes(input, chunk));
            var view = new ModelInfoView(restored.info(), restored.renderTargets().get(0), new AssetFileView(preamble));
            assertEquals(level, view.originVer());
            assertEquals(fileLoop, ModelOriginVersion.usesFileHandLoop(view.originVer(), false));
            var options = GeometryBakeOptions.forModel(view, true, false);
            assertEquals(level, options.originVersion());
            assertEquals(level, GeometryBakeOptions.forModel(view, false, false).originVersion());
            assertTrue(view.individualExtraPlayerUpdate());
            assertTrue(view.individualShadowPlayerUpdate());
            assertEquals(expected.toString(), preamble.getSchemaProperty(ModelFileConstant.PROP_MODEL_ID));
            input.position(0);
            assertEquals(expected, ModelFileIdentityReader.read(input).modelId());
        }
    }
}
