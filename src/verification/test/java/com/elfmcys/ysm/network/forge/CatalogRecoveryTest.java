package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSource;
import com.elfmcys.ysm.model.catalog.source.ModelPackScanner;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.service.ExportTestFixture;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.ActivationFailure;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.session.server.state.Selection;
import com.elfmcys.ysm.network.dispatch.SessionPublicationPacket;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource;
import com.elfmcys.ysm.proto.network.SessionDeltaFragmentProto;
import com.elfmcys.ysm.proto.network.SessionFullFragmentProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import us.hebi.quickbuf.ProtoMessage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.elfmcys.ysm.model.session.client.ClientModelSession.RuntimePermission.ALLOWED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(NativeLibraryExtension.class)
class CatalogRecoveryTest {
    private static final Map<String, Hash256> ANIMATIONS = Map.of("ysm\0idle", hash(-100));

    @Test
    void packTranslationPresenceSurvivesFullAndTranslationOnlyDelta(@TempDir Path directory) throws Exception {
        var initial = translatedPack(directory, "First translation");
        var updated = translatedPack(directory, "Second translation");
        try (var client = new ReceivingClient()) {
            var fullFragments = new ArrayList<SessionFullFragmentProto>();
            for (var fragment : SessionCollectionPublication.fullFragments(initial, client.nextTransfer)) {
                fullFragments.add(SessionFullFragmentProto.parseFrom(fragment.toByteArray()));
            }
            var full = client.adopt(fullFragments);
            assertEquals(initial, full);
            var deltaFragments = SessionCollectionPublication.activeFragments(full, updated, client.nextTransfer);
            assertEquals(1, deltaFragments.size());
            var delta = assertInstanceOf(SessionDeltaFragmentProto.class, deltaFragments.get(0));
            assertEquals(updated, client.adopt(List.of(SessionDeltaFragmentProto.parseFrom(delta.toByteArray()))));
        }
    }

    @Test
    void packTranslationMustBeValidUnicodeBeforePublication(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("ysm-pack.json"), """
            {"lang": {"en_us": {"name": "\\uD800"}}}
            """);
        var source = new ModelCatalogSource(CatalogRootKind.MODELS, directory, false);
        var error = assertThrows(IOException.class, () -> new ModelPackScanner().scan(source, directory));
        assertTrue(error.getMessage().contains("UTF-8"));
    }

    private static RemotePublicationSnapshot translatedPack(Path directory, String name) throws Exception {
        var packDirectory = Files.createDirectories(directory.resolve("translated"));
        Files.writeString(packDirectory.resolve("ysm-pack.json"), """
            {
                "name": "Base title",
                "description": "Base description",
                "lang": {
                    "zh_cn": {"name": "%s"},
                    "en_us": {"name": "", "description": "English description"},
                    "de_de": {},
                    "es_es": null
                }
            }
            """.formatted(name));
        var source = new ModelCatalogSource(CatalogRootKind.MODELS, directory, false);
        var pack = new ModelPackScanner().scan(source, packDirectory).orElseThrow();
        var translations = Map.of("zh_cn", new ModelPackDescriptor.LocalizedText(name, null), "en_us",
            new ModelPackDescriptor.LocalizedText("", "English description"), "de_de",
            new ModelPackDescriptor.LocalizedText(null, null));
        assertEquals(translations, pack.translations());
        var catalog = new CatalogSnapshot(Map.of(), List.of(pack), ModelScanReport.empty());
        var authority = new ServerModelSession.AuthoritySnapshot(catalog, Map.of(), Set.of(),
            new Selection.IntrinsicDefault(), false);
        var view = SessionCollectionPublication.view(authority, ANIMATIONS);
        assertEquals(List.of(pack), view.packs());
        return view;
    }

    @Test
    void combinedDeltaAtTheLimitAndFullFallbackSetTheNextDeltaBaseline() {
        int limit = SessionCollectionPublication.PROTOCOL_LIMITS.catalogRecords();
        var from = new ArrayList<PublicationEntry>(limit);
        var replacements = new ArrayList<PublicationEntry>(limit / 2 + 1);
        for (int index = 0; index < limit; index++)
            from.add(entry(index, "before/" + index + ".mxc", CatalogAccess.PUBLIC));
        for (int index = 0; index <= limit / 2; index++)
            replacements.add(entry(limit + index, "after/" + index + ".mxc", CatalogAccess.PUBLIC));

        var initial = view(from, Set.of(), List.of());
        var atLimit = new ArrayList<>(from.subList(0, limit / 2));
        atLimit.addAll(replacements.subList(0, limit / 2));
        var exact = view(atLimit, Set.of(), List.of());
        var beyondLimit = new ArrayList<>(from.subList(0, limit / 2 - 1));
        beyondLimit.addAll(replacements);
        var fullFallback = view(beyondLimit, Set.of(), List.of());

        try (var client = new ReceivingClient()) {
            client.adopt(SessionCollectionPublication.fullFragments(initial, client.nextTransfer));
            var exactParts = SessionCollectionPublication.activeFragments(initial, exact, client.nextTransfer);
            assertInstanceOf(SessionDeltaFragmentProto.class, exactParts.get(0));
            assertEquals(limit, exactParts.size());
            assertEquals(exact, client.adopt(exactParts));

            var restored = SessionCollectionPublication.activeFragments(exact, initial, client.nextTransfer);
            assertEquals(initial, client.adopt(restored));
            var replacement = SessionCollectionPublication.activeFragments(initial, fullFallback, client.nextTransfer);
            assertInstanceOf(SessionFullFragmentProto.class, replacement.get(0));
            assertEquals(fullFallback, client.adopt(replacement));

            var followUp = view(beyondLimit.subList(1, limit), Set.of(), List.of());
            var delta = SessionCollectionPublication.activeFragments(fullFallback, followUp, client.nextTransfer);
            assertEquals(1, delta.size());
            assertInstanceOf(SessionDeltaFragmentProto.class, delta.get(0));
            assertEquals(followUp, client.adopt(delta));
        }
    }

    @Test
    void everyBatchOfAnOversizedAddressCycleIsAnAdoptableView(@TempDir Path directory) throws Exception {
        var raw = ExportTestFixture.parse(directory.resolve("raw"));
        var content = ExportTestFixture.create(raw, directory.resolve("stable.mxc"), "stable.mxc", 123,
            PreviewSource.UNSPECIFIED, CatalogRootKind.MODELS);
        try (var representation = content.representation(); var client = new ReceivingClient()) {
            var record = ExportTestFixture.catalog(List.of(content)).catalog().byModelId().get(content.modelId());
            var stable =
                new PublicationEntry(representation.identity(), record.entry().path(), CatalogAccess.AUTHORIZED, true);
            var authorizedRecord = new CatalogRecord(
                new CatalogEntry(stable.modelId(), stable.path(), stable.access(), record.entry().presentation()),
                record.location(), record.binding());
            var outgoing = entry(-1, "replaced.mxc", CatalogAccess.AUTHORIZED);
            var incoming = entry(-2, "replaced.mxc", CatalogAccess.AUTHORIZED);
            var left = entry(-3, "left.mxc", CatalogAccess.PUBLIC);
            var right = entry(-4, "right.mxc", CatalogAccess.PUBLIC);
            var movedLeft = at(left, right.path(), true);
            var movedRight = at(right, left.path(), true);
            var currentPacks = List.of(pack("removed", ""), pack("stable", ""), pack("updated", "before"));
            var targetPacks = List.of(pack("added", ""), pack("stable", ""), pack("updated", "after"));
            int catalogLimit = SessionCollectionPublication.PROTOCOL_LIMITS.catalogRecords();
            int cycleSize = catalogLimit + 1;
            var cycle = new ArrayList<PublicationEntry>(cycleSize);
            for (int index = 0; index < cycleSize; index++)
                cycle.add(entry(index, "cycle/" + index + ".mxc", CatalogAccess.AUTHORIZED));
            var fixed = List.of(stable, outgoing, left, right);
            var initial = new ArrayList<>(fixed);
            initial.addAll(cycle.subList(0, catalogLimit - fixed.size()));
            var initialGrants = grants(initial);
            var full = view(initial, initialGrants, currentPacks);
            client.adopt(SessionCollectionPublication.fullFragments(full, client.nextTransfer));

            var sourceEntries = new ArrayList<>(fixed);
            sourceEntries.addAll(cycle);
            var source = view(sourceEntries, grants(sourceEntries), currentPacks);
            assertEquals(source,
                client.adopt(SessionCollectionPublication.deltaFragments(full, source, client.nextTransfer)));
            client.activateStable(stable, authorizedRecord);

            var targetEntries = new ArrayList<>(List.of(stable, incoming, movedLeft, movedRight));
            for (int index = 0; index < cycleSize; index++)
                targetEntries.add(at(cycle.get(index), cycle.get((index + 1) % cycleSize).path(), false));
            var target = view(targetEntries, Set.of(stable.modelId(), incoming.modelId()), targetPacks);
            assertThrows(SessionCollectionPublication.PublicationCapacityExceeded.class,
                () -> SessionCollectionPublication.activeFragments(source, target, client.nextTransfer));

            var baseline = source;
            int batches = 0;
            boolean observedOmission = false;
            var revoked = new HashSet<ModelId>();
            while (!baseline.equals(target)) {
                assertTrue(++batches <= 12, "The fixed recovery input should converge in a bounded number of batches");
                var batch = CatalogRecovery.next(baseline, target, client.nextTransfer);
                assertFalse(batch.parts().isEmpty());
                var accepted = client.adopt(batch.parts());
                assertEquals(batch.view(), accepted);
                assertNotEquals(baseline, accepted);
                assertEquals(stable, accepted.entries().get(stable.modelId()));
                assertEquals(ALLOWED, client.session.worldRuntimePermission(stable.modelId(), true));
                assertTrue(accepted.grants().contains(stable.modelId()));
                var stableState = client.session.activationSnapshot().orElseThrow().entries().get(stable.modelId());
                assertSame(authorizedRecord, assertInstanceOf(ActivationSnapshot.Ready.class, stableState).record());

                var replacement = accepted.entries().containsKey(outgoing.modelId()) ? outgoing : incoming;
                var retired = replacement == outgoing ? incoming : outgoing;
                assertEquals(replacement, accepted.entries().get(replacement.modelId()));
                assertFalse(accepted.entries().containsKey(retired.modelId()));
                assertTrue(accepted.grants().contains(replacement.modelId()));
                var currentLeft = accepted.entries().get(left.modelId());
                boolean swapped = movedLeft.equals(currentLeft);
                assertEquals(swapped ? movedLeft : left, currentLeft);
                assertEquals(swapped ? movedRight : right, accepted.entries().get(right.modelId()));

                for (var member : cycle) {
                    var observed = accepted.entries().get(member.modelId());
                    if (observed == null) {
                        observedOmission = true;
                        assertTrue(revoked.contains(member.modelId()),
                            "An installed use needs to see denial before its entry is temporarily omitted");
                    } else if (!observed.runtimeContentAllowed()) {
                        revoked.add(member.modelId());
                    }
                    assertEquals(observed != null && observed.runtimeContentAllowed(),
                        accepted.grants().contains(member.modelId()));
                }
                baseline = accepted;
            }
            assertTrue(observedOmission);
            assertTrue(batches > 2);
            var aligned = CatalogRecovery.next(baseline, target, client.nextTransfer);
            assertEquals(target, aligned.view());
            assertTrue(aligned.parts().isEmpty());
        }
    }

    @Test
    void decodedBytesCanForceRecoveryBeforeThePackRecordLimit() {
        var description = "x".repeat(FrameCodec.MAX_DECODED_PROTO_BYTES / 2);
        var bytesLimit = SessionCollectionPublication.PROTOCOL_LIMITS.decodedBytes();
        var packs = new ArrayList<ModelPackDescriptor>();
        for (int index = 0; index < bytesLimit / description.length(); index++)
            packs.add(pack("large-" + index, description));
        assertTrue(packs.size() < SessionCollectionPublication.PROTOCOL_LIMITS.packRecords());
        var source = view(List.of(), Set.of(), List.of());
        var target = view(List.of(), Set.of(), packs);
        try (var client = new ReceivingClient()) {
            client.adopt(SessionCollectionPublication.fullFragments(source, client.nextTransfer));
            var first = CatalogRecovery.next(source, target, client.nextTransfer);
            assertFalse(first.parts().isEmpty());
            assertNotEquals(target, first.view());
            assertEquals(first.view(), client.adopt(first.parts()));
            assertTrue(decodedBytes(first.parts()) <= bytesLimit);
            try (var packet = new SessionPublicationPacket(List.of(first.parts().get(0)));
                var frame = packet.buildFragment(0);
                var decoded = FrameCodec.decode(frame.bytes(), id -> ProtocolMessages.REGISTRY.find(id).isPresent())) {
                assertEquals(ProtocolMessages.SESSION_DELTA_FRAGMENT_ID, decoded.messageId());
                assertTrue(decoded.compressed());
            }
            var last = CatalogRecovery.next(first.view(), target, client.nextTransfer);
            assertEquals(target, last.view());
            assertEquals(target, client.adopt(last.parts()));
            assertTrue(decodedBytes(first.parts()) + decodedBytes(last.parts()) > bytesLimit);
        }
    }

    private static long decodedBytes(List<SessionDeltaFragmentProto> fragments) {
        return fragments.stream().mapToLong(SessionDeltaFragmentProto::getSerializedSize).sum();
    }

    private static Set<ModelId> grants(List<PublicationEntry> entries) {
        var grants = new HashSet<ModelId>();
        entries.stream().filter(entry -> entry.access() == CatalogAccess.AUTHORIZED)
            .forEach(entry -> grants.add(entry.modelId()));
        return grants;
    }

    private static RemotePublicationSnapshot view(List<PublicationEntry> entries, Set<ModelId> grants,
        List<ModelPackDescriptor> packs) {
        return new RemotePublicationSnapshot(entries, grants, packs.stream().sorted().toList(), ANIMATIONS);
    }

    private static PublicationEntry entry(int id, String path, CatalogAccess access) {
        return new PublicationEntry(new ModelFileIdentity(ModelId.fromHash(hash(id)), hash(id)),
            new HierarchyPath("local:" + path), access, true);
    }

    private static PublicationEntry at(PublicationEntry entry, HierarchyPath path, boolean allowed) {
        return new PublicationEntry(entry.identity(), path, entry.access(), allowed);
    }

    private static Hash256 hash(int marker) {
        return new Hash256(ByteBuffer.allocate(Hash256.SIZE).putInt(marker).array());
    }

    private static ModelPackDescriptor pack(String path, String description) {
        return new ModelPackDescriptor(CatalogRootKind.MODELS, "local:" + path, path, description, Map.of(), null, "",
            0);
    }

    private static final class ReceivingClient implements AutoCloseable {
        private final ClientModelSession session =
            new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        private final SessionCollectionPublication.Receiver receiver = new SessionCollectionPublication.Receiver();
        private long nextTransfer = 1;

        private ReceivingClient() {
            session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false);
            session.commitAcceptedSession();
        }

        private RemotePublicationSnapshot adopt(List<? extends ProtoMessage<?>> fragments) {
            assertFalse(fragments.isEmpty());
            var before = session.remoteSnapshot();
            for (int sequence = 0; sequence < fragments.size(); sequence++) {
                var fragment = fragments.get(sequence);
                boolean terminal = sequence == fragments.size() - 1;
                SessionCollectionPublication.Result result;
                if (fragment instanceof SessionFullFragmentProto full) {
                    assertEquals(nextTransfer, full.transferId());
                    assertEquals(sequence, full.sequence());
                    assertEquals(terminal, full.finalFragment());
                    result = receiver.acceptFull(full);
                } else {
                    var delta = assertInstanceOf(SessionDeltaFragmentProto.class, fragment);
                    assertEquals(nextTransfer, delta.transferId());
                    assertEquals(sequence, delta.sequence());
                    assertEquals(terminal, delta.finalFragment());
                    result = receiver.acceptDelta(delta);
                }
                if (terminal) {
                    assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status(),
                        () -> "Transfer " + nextTransfer + " failed: " + result.cause());
                    assertEquals(before, session.remoteSnapshot());
                    var applied = session.applyCatalogPublication(result.publication(), ANIMATIONS);
                    assertEquals(ClientModelSession.CatalogStatus.APPLIED, applied.status(),
                        () -> "Transfer " + nextTransfer + " failed adoption: " + applied.cause());
                    assertEquals(0, applied.missingRemovals());
                } else {
                    assertEquals(SessionCollectionPublication.Status.PENDING, result.status(),
                        () -> "Invalid part of transfer " + nextTransfer + ": " + result.cause());
                }
            }
            nextTransfer++;
            assertEquals(ClientModelSession.State.ACTIVE, session.state());
            return session.remoteSnapshot().orElseThrow();
        }

        private void activateStable(PublicationEntry stable, CatalogRecord record) {
            var publication = session.remoteSnapshot().orElseThrow();
            var states = new LinkedHashMap<ModelId, ActivationSnapshot.State>();
            var unavailable = new ActivationFailure(ActivationFailure.Kind.TRANSIENT_ACCESS, "fixture has no content");
            publication.entries().forEach((modelId, entry) -> states.put(modelId, modelId.equals(stable.modelId())
                ? new ActivationSnapshot.Ready(entry, record) : new ActivationSnapshot.Failed(entry, unavailable)));
            session.publishActivation(new ActivationSnapshot(publication, states));
        }

        @Override
        public void close() {
            session.close();
        }
    }
}
