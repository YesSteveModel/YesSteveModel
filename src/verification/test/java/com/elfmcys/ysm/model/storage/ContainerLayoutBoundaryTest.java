package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.model.catalog.content.ModelExporter;

import com.elfmcys.ysm.model.catalog.content.ManagedContainer;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerReader;
import com.elfmcys.ysm.format.container.ByteArraySeekableChannel;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ContainerLayoutBoundaryTest {
    @TempDir
    Path temp;

    @Test
    void exactPreambleAndMetadataAreUsableRemotelyWhileLocalOpenRequiresTheEntireFile() throws Exception {
        var bytes = StorageContainerFixture.bytes();
        var location = new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("fixture"));
        var path = Files.write(temp.resolve("direct.mxc"), bytes);
        var source = ManagedContainer.openDirect(path, location);
        try (var representation = source.representation(); var remote = new RemoteModelStore(temp.resolve("remote"));
            var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var asset = representation.view().getFileView().getAssetView();
            var preamble = Arrays.copyOf(bytes, asset.getContainerPreambleSize());
            var metadata = Arrays.copyOf(bytes, representation.metadataPrefixSize());
            try (var channel = new ByteArraySeekableChannel(preamble)) {
                var descriptor = AssetContainerReader.readVerifiedPreambleExact(channel);
                assertEquals(representation.containerId(), descriptor.getContainerId());
                assertEquals(bytes.length, descriptor.expectedInlineFileSize());
            }
            try (var channel = new ByteArraySeekableChannel(metadata)) {
                assertThrows(AssetLoadException.class, () -> AssetContainerReader.readVerifiedPreambleExact(channel));
            }
            assertThrows(AssetLoadException.class,
                () -> remote.commitMetadataPrefix(representation.identity(), ArrayBuffer.borrow(preamble)));
            assertThrows(AssetLoadException.class,
                () -> remote.commitMetadataPrefix(representation.identity(), ArrayBuffer.borrow(bytes)));
            assertTrue(remote.probeMetadata(representation.identity()).isEmpty());
            try (var committed =
                remote.commitMetadataPrefix(representation.identity(), ArrayBuffer.borrow(metadata)).representation();
                var reopened = remote.openContent(representation.identity()).representation()) {
                assertEquals(representation.identity(), committed.identity());
                assertEquals(representation.identity(), reopened.identity());
            }

            var converted = StorageContainerFixture.produce(ConvertedScope.of(temp, "v1"), cache, "builtin/fixture");
            var entry = new CatalogIndexEntry(converted.identity(), location, converted.file(), null, converted, null);
            try (var indexed = ManagedContainer.openIndexed(entry).representation();
                var resident = ManagedContainer.openResidentDefault(bytes, location).representation()) {
                assertEquals(representation.identity(), indexed.identity());
                assertEquals(representation.identity(), resident.identity());
            }
            Files.write(temp.resolve("sidecar.bin"), Arrays.copyOfRange(bytes, preamble.length, bytes.length));
            for (var invalid : new byte[][] {preamble, metadata, Arrays.copyOf(bytes, bytes.length - 1),
                Arrays.copyOf(bytes, bytes.length + 1)}) {
                Files.write(path, invalid);
                Files.write(converted.file(), invalid);
                assertThrows(AssetLoadException.class, () -> ManagedContainer.openDirect(path, location, source));
                assertThrows(AssetLoadException.class, () -> ManagedContainer.openIndexed(entry));
                assertThrows(AssetLoadException.class, () -> ManagedContainer.openResidentDefault(invalid, location));
                assertThrows(AssetLoadException.class, () -> ManagedContainer.verifyFile(path));
                var output = temp.resolve("output.mxc");
                try (var preview = TestPreviews.blank()) {
                    assertThrows(AssetLoadException.class, () -> ModelExporter.export(source, preview, output, null));
                    assertFalse(Files.exists(output));
                }
            }
        }
    }
}
