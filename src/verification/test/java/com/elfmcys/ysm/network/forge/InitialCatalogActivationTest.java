package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.container.AssetContainerReader;
import com.elfmcys.ysm.format.container.ByteArraySeekableChannel;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogPresentation;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.RemoteCatalogActivation;
import com.elfmcys.ysm.model.session.client.state.ActivationFailure;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.dispatch.SessionPublicationPacket;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.proto.network.MetadataPrefixFragmentProto;
import com.elfmcys.ysm.proto.network.MetadataPrefixRequestProto;
import com.elfmcys.ysm.proto.network.SessionFullFragmentProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoBytes;
import com.google.gson.JsonParser;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.DynamicMessage;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraftforge.network.ICustomPacket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(NativeLibraryExtension.class)
class InitialCatalogActivationTest {
    @Test
    void initialPublicationRequestsOnlyMissingMetadataAndPublishesOnlyMatchingPrefixes(@TempDir Path root)
        throws Exception {
        try (var a = namedModel(root, "a", "global:group/a.mxc", CatalogAccess.PUBLIC);
            var b = namedModel(root, "b", "local:group/b.mxc", CatalogAccess.AUTHORIZED);
            var c = namedModel(root, "c", "global:other/c.mxc", CatalogAccess.AUTHORIZED)) {
            var models = List.of(a, b, c);
            assertEquals(3, models.stream().map(model -> model.identity().containerId()).distinct().count());
            var publication = initialPublication(models, c.identity().modelId());
            var local = new CatalogIndexSnapshot(List.of(a.indexEntry()), List.of(), ModelScanReport.empty());
            var container = Files.readAllBytes(c.file());
            var descriptor = c.content().representation().view().getFileView().getAssetView();
            var preamble = Arrays.copyOf(container, descriptor.getContainerPreambleSize());
            var manifest = descriptor.getChunkInfo(ModelFileConstant.MANIFEST_CHUNK_NAME);
            var prefix = Arrays.copyOf(container, manifest.offset() + manifest.size());
            assertTrue(preamble.length < prefix.length && prefix.length < container.length);
            try (var channel = new ByteArraySeekableChannel(preamble)) {
                var verified = AssetContainerReader.readVerifiedPreambleExact(channel);
                assertEquals(c.identity().containerId(), verified.getContainerId());
                assertEquals(container.length, verified.expectedInlineFileSize());
            }

            var bare = root.resolve("bare-cache");
            seed(bare, b);
            assertMetadataIndex(bare, models, Set.of(b.identity()));
            activate(publication, local, bare, models, c, preamble, false);
            assertMetadataIndex(bare, models, Set.of(b.identity()));

            // The response envelope claims C while the complete, valid prefix actually belongs to A.
            var wrong = root.resolve("wrong-cache");
            seed(wrong, b);
            assertMetadataIndex(wrong, models, Set.of(b.identity()));
            activate(publication, local, wrong, models, c, bytes(a.metadataPrefix()), false);
            assertMetadataIndex(wrong, models, Set.of(b.identity()));

            var warm = root.resolve("warm-cache");
            seed(warm, b);
            assertMetadataIndex(warm, models, Set.of(b.identity()));
            activate(publication, local, warm, models, c, prefix, true);
            assertMetadataIndex(warm, models, Set.of(b.identity(), c.identity()));
            try (var store = new RemoteModelStore(warm);
                var reopened = store.openContent(c.identity()).representation()) {
                assertEquals(c.identity(), reopened.identity());
                assertArrayEquals(prefix, bytes(reopened.metadataPrefix().orElseThrow()));
            }

            // A fresh session must resolve A locally and B/C from the reopened persistent cache.
            activate(publication, local, warm, models, c, null, true);
        }
    }

    private static List<SessionFullFragmentProto> initialPublication(List<ModelAsset> models, ModelId granted)
        throws IOException {
        var records =
            models.stream().collect(Collectors.toMap(asset -> asset.identity().modelId(), ModelAsset::record));
        var catalog = new CatalogSnapshot(records, List.of(), ModelScanReport.empty());
        var server = new ServerModelSession(() -> catalog, false);
        assertTrue(server.activate());
        server.updateContentPolicy(true);
        var authority = server.commitCatalog(catalog, Set.of(granted)).current();
        var messages = SessionCollectionPublication.fullFragments(authority, server.allocatePublicationId(), Map.of());
        var entries = new HashMap<String, DynamicMessage>();
        var decoded = new ArrayList<SessionFullFragmentProto>();
        try (var packet = new SessionPublicationPacket(messages)) {
            for (var i = 0; i < packet.fragmentCount(); i++) {
                try (var frame = packet.buildFragment(i); var wire =
                    FrameCodec.decode(frame.bytes(), id -> id == ProtocolMessages.SESSION_FULL_FRAGMENT_ID)) {
                    assertEquals(0, wire.attachment().size());
                    var oracle = ProtobufJavaOracle.parse("ysm.network.SessionFullFragment", bytes(wire.protobuf()));
                    assertOnlyFields(oracle, Set.of("transfer_id", "sequence", "final_fragment", "catalog", "grants",
                        "pack_presentations", "default_animations"));
                    if (oracle.hasField(field(oracle, "catalog"))) {
                        var operation = (DynamicMessage)oracle.getField(field(oracle, "catalog"));
                        assertOnlyFields(operation, Set.of("op_type", "entries"));
                        for (var value : (List<?>)operation.getField(field(operation, "entries"))) {
                            var entry = (DynamicMessage)value;
                            assertNull(entries.put((String)entry.getField(field(entry, "model_id")), entry));
                        }
                    }
                    decoded.add(ProtocolBuffer.parse(wire.protobuf(), SessionFullFragmentProto::parseFrom));
                }
            }
        }
        assertEquals(records.keySet().stream().map(ModelId::toString).collect(Collectors.toSet()), entries.keySet());
        for (var asset : models) {
            var entry = entries.get(asset.identity().modelId().toString());
            var allowed = asset.access() == CatalogAccess.PUBLIC || asset.identity().modelId().equals(granted);
            assertOnlyFields(entry,
                Set.of("model_id", "container_id", "hierarchy_path", "access", "runtime_content_allowed"));
            assertEquals(ByteString.copyFrom(asset.identity().containerId().bytes()),
                entry.getField(field(entry, "container_id")));
            assertEquals(asset.location().value(), entry.getField(field(entry, "hierarchy_path")));
            assertEquals(asset.access() == CatalogAccess.PUBLIC ? 1 : 2,
                ((EnumValueDescriptor)entry.getField(field(entry, "access"))).getNumber());
            assertEquals(allowed, entry.getField(field(entry, "runtime_content_allowed")));
        }
        return decoded;
    }

    private static void activate(List<SessionFullFragmentProto> publication, CatalogIndexSnapshot local, Path cache,
        List<ModelAsset> models, ModelAsset missing, byte[] response, boolean allReady) throws Exception {
        var session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        assertTrue(session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false).orElseThrow().accepted());
        session.commitAcceptedSession();
        var receiver = new SessionCollectionPublication.Receiver();
        SessionCollectionPublication.Result result = null;
        for (var fragment : publication) {
            result = receiver.acceptFull(fragment);
        }
        assertEquals(SessionCollectionPublication.Status.COMPLETE, Objects.requireNonNull(result).status());
        assertEquals(ClientModelSession.CatalogStatus.APPLIED,
            session.applyCatalogPublication(result.publication(), Map.of()).status());

        var connection = new Connection(PacketFlow.CLIENTBOUND);
        var channel = new EmbeddedChannel(connection);
        connection.setProtocol(ConnectionProtocol.PLAY);
        var transfer = new ClientAssetTransfer(connection);
        var ingress = ClientNetworkIngress.open(connection);
        ingress.bind(transfer);
        var requests = new ArrayList<MetadataPrefixRequestProto>();
        try (var store = new RemoteModelStore(cache); var activation =
            new RemoteCatalogActivation(() -> local, CatalogSnapshot.empty(), store, transfer, Runnable::run)) {
            activation.activate(session.activationSnapshot().orElseThrow());
            if (response != null) {
                assertNull(activation.poll());
                assertInstanceOf(ActivationSnapshot.Pending.class,
                    session.activationSnapshot().orElseThrow().entries().get(missing.identity().modelId()));
                requests.addAll(drainRequests(channel));
                assertEquals(1, requests.size());
                assertEquals(Set.of(missing.identity().containerId()), requestedIds(requests));
                reply(connection, requests.get(0).dataTransferId(), missing.identity().containerId(), response);
            }
            try {
                for (var tick = 0; tick < 4 && !session.activationSnapshot().orElseThrow().terminal(); tick++) {
                    transfer.drainCompletions();
                    var ready = activation.poll();
                    if (ready != null)
                        session.publishActivation(ready);
                }
                var snapshot = session.activationSnapshot().orElseThrow();
                assertTrue(snapshot.terminal());
                requests.addAll(drainRequests(channel));
                assertEquals(response == null ? 0 : 1, requests.size());
                assertEquals(response == null ? Set.of() : Set.of(missing.identity().containerId()),
                    requestedIds(requests));
                for (var model : models) {
                    var state = snapshot.entries().get(model.identity().modelId());
                    if (!allReady && model == missing) {
                        var failed = assertInstanceOf(ActivationSnapshot.Failed.class, state);
                        assertEquals(ActivationFailure.Kind.DETERMINISTIC_CONTENT, failed.failure().kind());
                        assertFalse(session.catalog().byModelId().containsKey(model.identity().modelId()));
                    } else {
                        var ready = assertInstanceOf(ActivationSnapshot.Ready.class, state);
                        assertSame(ready.record(), session.catalog().byModelId().get(model.identity().modelId()));
                        var content = ready.record().binding().content();
                        var localHit = !local.findCandidates(model.identity()).isEmpty();
                        var expectedType = localHit ? ManagedContainer.class : RemoteModelContent.class;
                        assertInstanceOf(expectedType, content);
                        assertEquals(model.identity(), content.representation().identity());
                    }
                }
            } finally {
                session.catalog().byModelId().values()
                    .forEach(record -> record.binding().content().representation().close());
            }
        } finally {
            transfer.close();
            ingress.close();
            session.close();
            channel.finishAndReleaseAll();
        }
    }

    private static List<MetadataPrefixRequestProto> drainRequests(EmbeddedChannel channel) {
        channel.runPendingTasks();
        var requests = new ArrayList<MetadataPrefixRequestProto>();
        for (Object packet; (packet = channel.readOutbound()) != null;) {
            var custom = assertInstanceOf(ICustomPacket.class, packet);
            assertEquals(NetworkHandler.CHANNEL_NAME, custom.getName());
            var data = custom.getInternalData();
            try {
                var wire = new byte[data.readableBytes()];
                data.getBytes(data.readerIndex(), wire);
                try (var frame = FrameCodec.decode(wire, id -> id == ProtocolMessages.METADATA_PREFIX_REQUEST_ID)) {
                    assertEquals(0, frame.attachment().size());
                    requests.add(ProtocolBuffer.parse(frame.protobuf(), MetadataPrefixRequestProto::parseFrom));
                }
            } finally {
                data.release();
            }
        }
        return requests;
    }

    private static Set<Hash256> requestedIds(List<MetadataPrefixRequestProto> requests) {
        return requests.stream().flatMap(request -> request.containerIds().stream())
            .map(value -> new Hash256(ProtoBytes.copy(value))).collect(Collectors.toSet());
    }

    private static void reply(Connection connection, long transferId, Hash256 expected, byte[] prefix) {
        var message = MetadataPrefixFragmentProto.newBuilder().setDataTransferId(transferId)
            .setContainerId(ProtoBytes.wrap(expected)).setFinalFragment(true).setPayload(ByteBuffer.wrap(prefix))
            .build();
        try (var protobuf = ProtocolBuffer.serialize(message); var empty = ArrayBuffer.allocate(0);
            var frame = FrameCodec.encode(ProtocolMessages.METADATA_PREFIX_FRAGMENT_ID, protobuf, empty);
            var wire = FrameCodec.decode(frame.bytes(), id -> id == ProtocolMessages.METADATA_PREFIX_FRAGMENT_ID)) {
            var decoded = ProtocolBuffer.parse(wire.protobuf(), MetadataPrefixFragmentProto::parseFrom);
            ClientNetworkIngress.receive(connection, decoded, transfer -> transfer.acceptMetadata(decoded));
        }
    }

    private static void seed(Path cache, ModelAsset asset) throws IOException {
        try (var store = new RemoteModelStore(cache);
            var committed = store.commitMetadataPrefix(asset.identity(), asset.metadataPrefix()).representation()) {
            assertEquals(asset.identity(), committed.identity());
        }
    }

    private static void assertMetadataIndex(Path root, List<ModelAsset> models, Set<ModelFileIdentity> expected)
        throws IOException {
        try (var cache = new AtomicSharedCache(root)) {
            var index = cache.remoteIndex();
            for (var asset : models) {
                var identity = asset.identity();
                assertEquals(expected.contains(identity),
                    index.find(ExactKind.METADATA, identity.modelId() + "/" + identity.containerId()).isPresent(),
                    identity.toString());
            }
        }
    }

    private static ModelAsset namedModel(Path root, String name, String path, CatalogAccess access) throws Exception {
        var resource = InitialCatalogActivationTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var template = Path.of(Objects.requireNonNull(resource).toURI()).getParent();
        var input = Files.createDirectories(root.resolve(name));
        try (var paths = Files.walk(template)) {
            for (var source : paths.toList()) {
                var target = input.resolve(template.relativize(source));
                if (Files.isDirectory(source))
                    Files.createDirectories(target);
                else
                    Files.copy(source, target);
            }
        }
        var declaration = input.resolve("ysm.json");
        var json = JsonParser.parseString(Files.readString(declaration)).getAsJsonObject();
        json.addProperty("owner", "fixture");
        json.addProperty("name", name);
        Files.writeString(declaration, json.toString());
        var location = CatalogLocation.parse(path);
        try (var directory = new Directory(input)) {
            var file = ModelParser.parse(directory, Files.createDirectories(root.resolve(name + "-output")),
                DefaultAnimationFilter.keepAll());
            var asset = new ModelAsset(file, location, access, ManagedContainer.openDirect(file, location));
            assertEquals(ModelId.parse("fixture/" + name), asset.identity().modelId());
            return asset;
        }
    }

    private static void assertOnlyFields(DynamicMessage message, Set<String> allowed) {
        var actual = message.getAllFields().keySet().stream().map(FieldDescriptor::getName).collect(Collectors.toSet());
        assertTrue(allowed.containsAll(actual), () -> "Unexpected fields " + actual + ", allowed " + allowed);
        assertTrue(message.getUnknownFields().asMap().isEmpty());
    }

    private static FieldDescriptor field(DynamicMessage message, String name) {
        return ProtobufJavaOracle.field(message.getDescriptorForType(), name);
    }

    private static byte[] bytes(UniBuffer source) {
        var bytes = new byte[source.size()];
        source.nio().get(bytes);
        return bytes;
    }

    private record ModelAsset(Path file, CatalogLocation location, CatalogAccess access,
        ManagedContainer content) implements AutoCloseable {
        ModelFileIdentity identity() {
            return content.representation().identity();
        }

        UniBuffer metadataPrefix() {
            return content.representation().metadataPrefix().orElseThrow();
        }

        CatalogIndexEntry indexEntry() {
            return new CatalogIndexEntry(identity(), location, file);
        }

        CatalogRecord record() {
            var entry = new CatalogEntry(identity().modelId(), new HierarchyPath(location.value()), access,
                CatalogPresentation.empty(location.entry()));
            return new CatalogRecord(entry, location, new CatalogContentBinding(identity().modelId(), content));
        }

        @Override
        public void close() {
            content.representation().close();
        }
    }
}
