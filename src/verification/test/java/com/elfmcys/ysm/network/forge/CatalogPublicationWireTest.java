package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.network.dispatch.SessionPublicationPacket;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.proto.network.CatalogCollectionOperationProto;
import com.elfmcys.ysm.proto.network.CatalogPublicationProto;
import com.elfmcys.ysm.proto.network.CollectionOperationType;
import com.elfmcys.ysm.proto.network.DefaultAnimationProto;
import com.elfmcys.ysm.proto.network.DefaultAnimationCollectionOperationProto;
import com.elfmcys.ysm.proto.network.GrantCollectionOperationProto;
import com.elfmcys.ysm.proto.network.PackPresentationCollectionOperationProto;
import com.elfmcys.ysm.proto.network.PackPresentationProto;
import com.elfmcys.ysm.proto.network.SessionDeltaFragmentProto;
import com.elfmcys.ysm.proto.network.SessionFullFragmentProto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoBytes;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

class CatalogPublicationWireTest {
    private static final String ANIMATION = "ysm\0idle";

    @Test
    void publicationPreservesEveryOrdinaryNamespaceIncludingBuiltinDefault() {
        for (var address : List.of("global:model.mxc", "global:model.mxc", "local:model.mxc", "local:model.mxc",
            "builtin:other", "builtin:default")) {
            var expected = new PublicationEntry(new ModelFileIdentity(ModelId.fromHash(hash(1)), hash(11)),
                new HierarchyPath(address), CatalogAccess.PUBLIC, true);
            var receiver = new SessionCollectionPublication.Receiver();
            var publication = completeFull(receiver, List.of(expected), Set.of(), Map.of());
            var catalog = assertInstanceOf(RemoteCatalogPublication.Catalog.class, publication.operations().get(0));
            assertEquals(List.of(expected), catalog.entries());
        }
    }

    @Test
    void publicationRejectsOldAddressesAndTheIntrinsicAddress() {
        for (var address : List.of("$YSM_GLOBAL/custom/model.mxc", "$YSM_LOCAL/custom/model.mxc",
            "$YSM_BUILTIN/default", "default", "builtin:/other", "unknown:model")) {
            var value = publication(entry(1, 11, "model.mxc")).toBuilder().setHierarchyPath(address).build();
            var fragment = SessionFullFragmentProto.newBuilder().setTransferId(1).setSequence(0)
                .setCatalog(CatalogCollectionOperationProto.newBuilder().setOpType(full()).addEntries(value).build())
                .build();
            assertInvalid(new SessionCollectionPublication.Receiver().acceptFull(fragment));
        }
    }

    @Test
    void runtimeContentDenialChangesOnlyTheRecipientProjection() {
        var source = entry(1, 11, "restricted");
        var permitted = new PublicationEntry(source.identity(), source.path(), CatalogAccess.AUTHORIZED, true);
        var denied = new PublicationEntry(source.identity(), source.path(), CatalogAccess.AUTHORIZED, false);
        var animations = Map.of(ANIMATION, hash(90));
        var receiver = new SessionCollectionPublication.Receiver();
        var session = beginSession();
        apply(session, completeFull(receiver, List.of(permitted), Set.of(), animations), animations);
        var result = receiver.acceptDelta(catalogAdd(2, 0, true, denied));
        assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
        var publication = apply(session, result.publication(), animations);
        var observed = publication.entries().get(source.modelId());
        assertFalse(observed.runtimeContentAllowed());
        assertEquals(true, observed.sameContent(permitted));
        assertEquals(Set.of(), publication.grants());
    }

    @Test
    void fullPublicationAcceptsOutOfOrderCoverageAndIdenticalDuplicates() {
        var expectedAnimations = Map.of(ANIMATION, hash(90));
        var receiver = new SessionCollectionPublication.Receiver();
        var entry = entry(1, 11, "first");
        var fragments = full(1, List.of(entry), Set.of(entry.modelId()), expectedAnimations);

        assertPending(receiver.acceptFull(fragments.get(3)));
        assertPending(receiver.acceptFull(full(1, List.of(entry), Set.of(entry.modelId()), expectedAnimations).get(3)));
        assertPending(receiver.acceptFull(fragments.get(0)));
        assertPending(receiver.acceptFull(fragments.get(2)));
        var result = receiver.acceptFull(fragments.get(1));

        assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
        var publication = apply(beginSession(), result.publication(), expectedAnimations);
        assertEquals(Set.of(entry.modelId()), publication.entries().keySet());
        assertEquals(Set.of(entry.modelId()), publication.grants());
        assertEquals(expectedAnimations, publication.defaultAnimations());
    }

    @Test
    void firstPublicationMustBeFullTransferOneWithAllCollections() {
        var expected = Map.of(ANIMATION, hash(90));
        var deltaFirst = new SessionCollectionPublication.Receiver().acceptDelta(grantDelta(1, 0, true, clear()));
        var wrongId =
            new SessionCollectionPublication.Receiver().acceptFull(full(2, List.of(), Set.of(), expected).get(0));
        var incomplete = new SessionCollectionPublication.Receiver().acceptFull(catalogFull(1, 0, true, List.of()));

        assertInvalid(deltaFirst);
        assertInvalid(wrongId);
        assertInvalid(incomplete);
    }

    @Test
    void publicationIdsIncreaseUnsignedAndTerminalIdsNeverReopen() {
        var expected = Map.of(ANIMATION, hash(90));
        var receiver = new SessionCollectionPublication.Receiver();
        completeFull(receiver, expected);

        var second = receiver.acceptDelta(grantDelta(2, 0, true, clear()));
        assertEquals(SessionCollectionPublication.Status.COMPLETE, second.status());
        assertInvalid(receiver.acceptDelta(grantDelta(2, 0, true, clear())));

        var nextReceiver = new SessionCollectionPublication.Receiver();
        completeFull(nextReceiver, expected);
        var maximum = nextReceiver.acceptDelta(grantDelta(-1L, 0, true, clear()));
        assertEquals(SessionCollectionPublication.Status.COMPLETE, maximum.status());
        assertInvalid(nextReceiver.acceptDelta(grantDelta(3, 0, true, clear())));
    }

    @Test
    void conflictingDuplicateAndImpossibleFinalCoverageAreIntrinsicFailures() {
        var receiver = new SessionCollectionPublication.Receiver();
        var first = catalogFull(1, 0, false, List.of(entry(1, 11, "first")));
        assertPending(receiver.acceptFull(first));
        assertInvalid(receiver.acceptFull(catalogFull(1, 0, false, List.of(entry(2, 12, "second")))));

        var finalReceiver = new SessionCollectionPublication.Receiver();
        assertPending(finalReceiver.acceptFull(catalogFull(1, 1, true, List.of(entry(1, 11, "first")))));
        assertInvalid(finalReceiver.acceptFull(grantFull(1, 2, false, Set.of())));
    }

    @Test
    void deltaRejectsCrossPacketConflictsAndClearRemoveCombination() {
        var expected = Map.of(ANIMATION, hash(90));
        var receiver = new SessionCollectionPublication.Receiver();
        var entry = entry(1, 11, "first");
        completeFull(receiver, List.of(entry), Set.of(), expected);
        assertPending(receiver.acceptDelta(catalogRemove(2, 0, false, entry.modelId())));
        assertInvalid(receiver.acceptDelta(catalogAdd(2, 1, true, entry)));

        var clearReceiver = new SessionCollectionPublication.Receiver();
        completeFull(clearReceiver, List.of(entry), Set.of(), expected);
        assertPending(clearReceiver.acceptDelta(grantDelta(2, 0, false, clear())));
        assertInvalid(clearReceiver.acceptDelta(grantDelta(2, 1, true, GrantCollectionOperationProto.newBuilder()
            .setOpType(remove()).addModelIds(entry.modelId().toString()).build())));
    }

    @Test
    void structurallyValidDeltaForAnotherBaselineIsDiscardedAtomically() {
        var expected = Map.of(ANIMATION, hash(90));
        var receiver = new SessionCollectionPublication.Receiver();
        var stale = entry(1, 11, "shared");
        var staleSession = beginSession();
        var baseline = apply(staleSession, completeFull(receiver, List.of(stale), Set.of(), expected), expected);
        var current = entry(2, 12, "shared");

        var result = receiver.acceptDelta(catalogAdd(2, 0, true, current));
        assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
        assertEquals(List.of(current),
            assertInstanceOf(RemoteCatalogPublication.Catalog.class, result.publication().operations().get(0))
                .entries());
        var evaluated = staleSession.applyCatalogPublication(result.publication(), expected);
        assertEquals(ClientModelSession.CatalogStatus.BASELINE_DRIFT, evaluated.status());
        assertSame(baseline, staleSession.remoteSnapshot().orElseThrow());
        assertEquals(ClientModelSession.State.ACTIVE, staleSession.state());

        var matchingSession = beginSession();
        apply(matchingSession, completeFull(new SessionCollectionPublication.Receiver(), expected), expected);
        assertEquals(Map.of(current.modelId(), current),
            apply(matchingSession, result.publication(), expected).entries());
    }

    @Test
    void grantForAnUnmentionedMemberDependsOnTheBaseline() {
        var receiver = new SessionCollectionPublication.Receiver();
        var staleSession = beginSession();
        var baseline = apply(staleSession, completeFull(receiver, Map.of()), Map.of());
        var granted = entry(1, 11, "member");
        var matchingSession = beginSession();
        apply(matchingSession,
            completeFull(new SessionCollectionPublication.Receiver(), List.of(granted), Set.of(), Map.of()), Map.of());

        var grants = GrantCollectionOperationProto.newBuilder().setOpType(add())
            .addModelIds(granted.modelId().toString()).build();
        var result = receiver.acceptDelta(grantDelta(2, 0, true, grants));
        assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
        assertEquals(ClientModelSession.CatalogStatus.BASELINE_DRIFT,
            staleSession.applyCatalogPublication(result.publication(), Map.of()).status());
        assertSame(baseline, staleSession.remoteSnapshot().orElseThrow());
        assertEquals(Set.of(granted.modelId()), apply(matchingSession, result.publication(), Map.of()).grants());
    }

    @Test
    void repeatedPathWithinTheIncomingOperationIsInvalidEvenWithAnEmptyBaseline() {
        var receiver = new SessionCollectionPublication.Receiver();
        var session = beginSession();
        var baseline = apply(session, completeFull(receiver, Map.of()), Map.of());
        assertPending(receiver.acceptDelta(catalogAdd(2, 0, false, entry(1, 11, "shared"))));
        var result = receiver.acceptDelta(catalogAdd(2, 1, true, entry(2, 12, "shared")));
        assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
        assertEquals(ClientModelSession.CatalogStatus.INVALID,
            session.applyCatalogPublication(result.publication(), Map.of()).status());
        assertSame(baseline, session.remoteSnapshot().orElseThrow());
    }

    @ParameterizedTest
    @EnumSource(value = CollectionOperationType.class, names = {"REMOVE", "CLEAR"})
    void deltaAppliesAllFourCollectionsOnlyAfterExactCoverage(CollectionOperationType exclusion) {
        var expected = Map.of(ANIMATION, hash(90));
        var receiver = new SessionCollectionPublication.Receiver();
        var first = entry(1, 11, "first");
        var second = entry(2, 12, "second");
        var session = beginSession();
        var baseline = apply(session,
            completeFull(receiver, List.of(first), Set.of(first.modelId()), List.of(pack("old")), expected), expected);
        var removeOldCatalog = exclusion == CollectionOperationType.CLEAR
            ? SessionDeltaFragmentProto.newBuilder().setTransferId(2).setSequence(0)
                .setCatalog(CatalogCollectionOperationProto.newBuilder().setOpType(exclusion).build()).build()
            : catalogRemove(2, 0, false, first.modelId());
        var fragments = List.of(removeOldCatalog, catalogAdd(2, 1, false, second), grantDelta(2, 2, false, clear()),
            grantDelta(2, 3, false,
                GrantCollectionOperationProto
                    .newBuilder().setOpType(add()).addModelIds(second.modelId().toString()).build()),
            packRemove(2, 4, false, "old/"), packAdd(2, 5, false, pack("new")),
            animationDelta(2, 6, false,
                DefaultAnimationCollectionOperationProto.newBuilder()
                    .setOpType(com.elfmcys.ysm.proto.network.CollectionOperationType.CLEAR).build()),
            animationDelta(2, 7, true,
                DefaultAnimationCollectionOperationProto.newBuilder().setOpType(add()).addEntries(
                    DefaultAnimationProto.newBuilder().setName(ANIMATION).setHash(ProtoBytes.wrap(hash(90))).build())
                    .build()));

        for (var index = fragments.size() - 1; index > 0; index--) {
            assertPending(receiver.acceptDelta(fragments.get(index)));
            assertSame(baseline, session.remoteSnapshot().orElseThrow());
        }
        var result = receiver.acceptDelta(fragments.get(0));

        assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
        assertSame(baseline, session.remoteSnapshot().orElseThrow());
        var publication = apply(session, result.publication(), expected);
        assertEquals(Set.of(second.modelId()), publication.entries().keySet());
        assertEquals(Set.of(second.modelId()), publication.grants());
        assertEquals(List.of("local:new"), publication.packs().stream().map(ModelPackDescriptor::hierarchy).toList());
        assertEquals(expected, publication.defaultAnimations());
    }

    @Test
    void businessLimitsRejectBeforeFragmentRetentionCanGrow() {
        var limits = new SessionCollectionPublication.Limits(4, 10_000, 1, 1, 1, 1);
        var receiver = new SessionCollectionPublication.Receiver(limits);
        assertInvalid(
            receiver.acceptFull(catalogFull(1, 0, false, List.of(entry(1, 11, "first"), entry(2, 12, "second")))));

        var bytes =
            new SessionCollectionPublication.Receiver(new SessionCollectionPublication.Limits(4, 1, 4, 4, 4, 4));
        assertInvalid(bytes.acceptFull(catalogFull(1, 0, false, List.of())));

        var coverage = new SessionCollectionPublication.Receiver(limits);
        assertInvalid(coverage.acceptFull(catalogFull(1, 4, false, List.of())));
    }

    @Test
    void grantPublicationFramesAreNeverProtocolCompressed() throws Exception {
        var identity = "o".repeat(32) + "/" + "n".repeat(32) + "@1.0.0+" + "a".repeat(122);
        var message = SessionDeltaFragmentProto.newBuilder().setTransferId(2).setSequence(0).setFinalFragment(true)
            .setGrants(GrantCollectionOperationProto.newBuilder().setOpType(add()).addModelIds(identity).build())
            .build();
        try (var packet = new SessionPublicationPacket(List.of(message)); var frame = packet.buildFragment(0);
            var decoded = FrameCodec.decode(frame.bytes(), id -> ProtocolMessages.REGISTRY.find(id).isPresent())) {
            assertFalse(decoded.compressed());
            assertEquals(ProtocolMessages.SESSION_DELTA_FRAGMENT_ID, decoded.messageId());
            var independent = ProtobufJavaOracle.parse("ysm.network.SessionDeltaFragment", bytes(decoded.protobuf()));
            assertEquals(2L, field(independent, "transfer_id"));
            assertEquals("grants",
                independent.getOneofFieldDescriptor(independent.getDescriptorForType().getOneofs().get(0)).getName());
            var grants = (DynamicMessage)field(independent, "grants");
            assertEquals(2, ((Descriptors.EnumValueDescriptor)field(grants, "op_type")).getNumber());
            assertEquals(identity, repeatedField(grants, "model_ids", 0));
        }
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(com.elfmcys.ysm.testutil.NativeLibraryExtension.class)
    void encodedGrantRevocationRemovesTheGrantWithoutRetiringThePublication(
        @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var raw = com.elfmcys.ysm.model.service.ExportTestFixture.parse(directory.resolve("raw"));
        var content = com.elfmcys.ysm.model.service.ExportTestFixture.create(raw, directory.resolve("restricted.mxc"),
            "restricted.mxc", 1, com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource.UNSPECIFIED,
            CatalogRootKind.MODELS);
        try {
            var modelId = ModelId.fromHash(hash(1));
            assertEquals(modelId, content.modelId());
            var original = com.elfmcys.ysm.model.service.ExportTestFixture.catalog(List.of(content)).catalog()
                .byModelId().get(modelId);
            var entry = original.entry();
            var record = new com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord(
                new com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry(modelId, entry.path(), CatalogAccess.AUTHORIZED,
                    entry.presentation()),
                original.location(), original.binding());
            var catalog = new com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot(Map.of(modelId, record), List.of(),
                com.elfmcys.ysm.model.domain.ModelScanReport.empty());
            var containers = Map.of(content.representation().containerId(), record);
            var selection = new com.elfmcys.ysm.model.session.server.state.Selection.IntrinsicDefault();
            var granted = new com.elfmcys.ysm.model.session.server.ServerModelSession.AuthoritySnapshot(catalog,
                containers, Set.of(modelId), selection, true);
            var revoked = new com.elfmcys.ysm.model.session.server.ServerModelSession.AuthoritySnapshot(catalog,
                containers, Set.of(), selection, true);
            var receiver = new SessionCollectionPublication.Receiver();
            SessionCollectionPublication.Result result = null;
            for (var message : SessionCollectionPublication.fullFragments(granted, 1, Map.of()))
                result = receiver.acceptFull(wire(message, SessionFullFragmentProto::parseFrom));
            assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
            var session = beginSession();
            var baseline = apply(session, result.publication(), Map.of());
            assertEquals(Set.of(modelId), baseline.grants());
            assertEquals(true, baseline.entries().get(modelId).runtimeContentAllowed());
            var transition =
                new com.elfmcys.ysm.model.session.server.ServerModelSession.CatalogTransition(granted, revoked);
            for (var message : SessionCollectionPublication.deltaFragments(transition, 2))
                result = receiver.acceptDelta(wire(message, SessionDeltaFragmentProto::parseFrom));
            assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
            var publication = apply(session, result.publication(), Map.of());
            assertEquals(Set.of(), publication.grants());
            assertEquals(Set.of(modelId), publication.entries().keySet());
            assertFalse(publication.entries().get(modelId).runtimeContentAllowed());
            assertEquals(Set.of(modelId), baseline.grants());
        } finally {
            content.representation().close();
        }
    }

    @Test
    void grantRemovalRequiresAKeyAndClearStillForbidsPayload() throws Exception {
        var entry = entry(1, 11, "first");
        for (var operation : List.of(GrantCollectionOperationProto.newBuilder().setOpType(remove()).build(),
            clear().toBuilder().addModelIds(entry.modelId().toString()).build())) {
            var receiver = new SessionCollectionPublication.Receiver();
            completeFull(receiver, List.of(entry), Set.of(entry.modelId()), Map.of());
            assertInvalid(
                receiver.acceptDelta(wire(grantDelta(2, 0, true, operation), SessionDeltaFragmentProto::parseFrom)));
        }
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(com.elfmcys.ysm.testutil.NativeLibraryExtension.class)
    void animationRemoveUsesOnlyNaturalKeysAndKeepsTheRequiredDictionary() throws Exception {
        var expected = Map.of(ANIMATION, hash(90));
        var receiver = new SessionCollectionPublication.Receiver();
        var session = beginSession();
        apply(session, completeFull(receiver, expected), expected);
        var operation =
            DefaultAnimationCollectionOperationProto.newBuilder().setOpType(remove()).addNames("ysm\0obsolete").build();
        var result =
            receiver.acceptDelta(wire(animationDelta(2, 0, true, operation), SessionDeltaFragmentProto::parseFrom));
        assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
        var evaluated = session.applyCatalogPublication(result.publication(), expected);
        assertEquals(ClientModelSession.CatalogStatus.APPLIED, evaluated.status());
        assertEquals(expected, session.remoteSnapshot().orElseThrow().defaultAnimations());
        assertEquals(1, evaluated.missingRemovals());
        for (var invalid : List.of(DefaultAnimationCollectionOperationProto.newBuilder().setOpType(remove()).build(),
            operation.toBuilder()
                .addEntries(
                    DefaultAnimationProto.newBuilder().setName(ANIMATION).setHash(ProtoBytes.wrap(hash(90))).build())
                .build())) {
            var next = new SessionCollectionPublication.Receiver();
            completeFull(next, expected);
            assertInvalid(
                next.acceptDelta(wire(animationDelta(2, 0, true, invalid), SessionDeltaFragmentProto::parseFrom)));
        }

        var removeRequired =
            DefaultAnimationCollectionOperationProto.newBuilder().setOpType(remove()).addNames(ANIMATION).build();
        var original = session.remoteSnapshot().orElseThrow();
        var complete = receiver
            .acceptDelta(wire(animationDelta(3, 0, true, removeRequired), SessionDeltaFragmentProto::parseFrom));
        assertEquals(SessionCollectionPublication.Status.COMPLETE, complete.status());
        assertEquals(ClientModelSession.CatalogStatus.INVALID,
            session.applyCatalogPublication(complete.publication(), expected).status());
        assertSame(original, session.remoteSnapshot().orElseThrow());
    }

    private static ClientModelSession beginSession() {
        var session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false);
        session.commitAcceptedSession();
        return session;
    }

    private static RemotePublicationSnapshot apply(ClientModelSession session, RemoteCatalogPublication operation,
        Map<String, Hash256> animations) {
        assertEquals(ClientModelSession.CatalogStatus.APPLIED,
            session.applyCatalogPublication(operation, animations).status());
        return session.remoteSnapshot().orElseThrow();
    }

    private static <T extends us.hebi.quickbuf.ProtoMessage<T>> T wire(T message,
        com.elfmcys.ysm.network.protocol.ProtocolMessageSpec.Parser<T> parser) throws Exception {
        try (var packet = new SessionPublicationPacket(List.of(message)); var frame = packet.buildFragment(0);
            var decoded = FrameCodec.decode(frame.bytes(), id -> ProtocolMessages.REGISTRY.find(id).isPresent())) {
            return com.elfmcys.ysm.network.ProtocolBuffer.parse(decoded.protobuf(), parser);
        }
    }

    private static byte[] bytes(UniBuffer buffer) {
        try (var array = buffer.copyArray()) {
            return Arrays.copyOfRange(array.array(), array.arrayOffset(), array.arrayOffset() + array.size());
        }
    }

    private static Object field(DynamicMessage message, String name) {
        return message.getField(ProtobufJavaOracle.field(message.getDescriptorForType(), name));
    }

    private static Object repeatedField(DynamicMessage message, String name, int index) {
        return message.getRepeatedField(ProtobufJavaOracle.field(message.getDescriptorForType(), name), index);
    }

    private static RemoteCatalogPublication completeFull(SessionCollectionPublication.Receiver receiver,
        Map<String, Hash256> animations) {
        return completeFull(receiver, List.of(), Set.of(), animations);
    }

    private static RemoteCatalogPublication completeFull(SessionCollectionPublication.Receiver receiver,
        List<PublicationEntry> entries, Set<ModelId> grants, Map<String, Hash256> animations) {
        return completeFull(receiver, entries, grants, List.of(), animations);
    }

    private static RemoteCatalogPublication completeFull(SessionCollectionPublication.Receiver receiver,
        List<PublicationEntry> entries, Set<ModelId> grants, List<ModelPackDescriptor> packs,
        Map<String, Hash256> animations) {
        SessionCollectionPublication.Result result = null;
        for (var fragment : full(1, entries, grants, packs, animations)) {
            result = receiver.acceptFull(fragment);
        }
        assertEquals(SessionCollectionPublication.Status.COMPLETE, result.status());
        return result.publication();
    }

    private static List<SessionFullFragmentProto> full(long transferId, List<PublicationEntry> entries,
        Set<ModelId> grants, Map<String, Hash256> animations) {
        return full(transferId, entries, grants, List.of(), animations);
    }

    private static List<SessionFullFragmentProto> full(long transferId, List<PublicationEntry> entries,
        Set<ModelId> grants, List<ModelPackDescriptor> packs, Map<String, Hash256> animations) {
        return List.of(catalogFull(transferId, 0, false, entries), grantFull(transferId, 1, false, grants),
            packFull(transferId, 2, false, packs), animationFull(transferId, 3, true, animations));
    }

    private static SessionFullFragmentProto catalogFull(long transferId, int sequence, boolean terminal,
        List<PublicationEntry> entries) {
        var operation = CatalogCollectionOperationProto.newBuilder().setOpType(full());
        entries.forEach(entry -> operation.addEntries(publication(entry)));
        return SessionFullFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal).setCatalog(operation.build()).build();
    }

    private static SessionFullFragmentProto grantFull(long transferId, int sequence, boolean terminal,
        Set<ModelId> grants) {
        var operation = GrantCollectionOperationProto.newBuilder().setOpType(full());
        grants.stream().sorted().forEach(hash -> operation.addModelIds(hash.toString()));
        return SessionFullFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal).setGrants(operation.build()).build();
    }

    private static SessionFullFragmentProto packFull(long transferId, int sequence, boolean terminal) {
        return packFull(transferId, sequence, terminal, List.of());
    }

    private static SessionFullFragmentProto packFull(long transferId, int sequence, boolean terminal,
        List<ModelPackDescriptor> packs) {
        var operation = PackPresentationCollectionOperationProto.newBuilder().setOpType(full());
        packs.forEach(pack -> operation.addEntries(packMessage(pack)));
        return SessionFullFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal).setPackPresentations(operation.build()).build();
    }

    private static SessionFullFragmentProto animationFull(long transferId, int sequence, boolean terminal,
        Map<String, Hash256> animations) {
        var operation = DefaultAnimationCollectionOperationProto.newBuilder().setOpType(full());
        animations.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .forEach(entry -> operation.addEntries(DefaultAnimationProto.newBuilder().setName(entry.getKey())
                .setHash(ProtoBytes.wrap(entry.getValue())).build()));
        return SessionFullFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal).setDefaultAnimations(operation.build()).build();
    }

    private static SessionDeltaFragmentProto catalogRemove(long transferId, int sequence, boolean terminal,
        ModelId modelId) {
        return SessionDeltaFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal).setCatalog(CatalogCollectionOperationProto.newBuilder().setOpType(remove())
                .addModelIds(modelId.toString()).build())
            .build();
    }

    private static SessionDeltaFragmentProto catalogAdd(long transferId, int sequence, boolean terminal,
        PublicationEntry entry) {
        return SessionDeltaFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal)
            .setCatalog(
                CatalogCollectionOperationProto.newBuilder().setOpType(add()).addEntries(publication(entry)).build())
            .build();
    }

    private static SessionDeltaFragmentProto grantDelta(long transferId, int sequence, boolean terminal,
        GrantCollectionOperationProto operation) {
        return SessionDeltaFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal).setGrants(operation).build();
    }

    private static SessionDeltaFragmentProto packRemove(long transferId, int sequence, boolean terminal,
        String hierarchy) {
        return SessionDeltaFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal)
            .setPackPresentations(PackPresentationCollectionOperationProto.newBuilder().setOpType(remove())
                .addHierarchyPaths(
                    "local:" + (hierarchy.endsWith("/") ? hierarchy.substring(0, hierarchy.length() - 1) : hierarchy))
                .build())
            .build();
    }

    private static SessionDeltaFragmentProto packAdd(long transferId, int sequence, boolean terminal,
        ModelPackDescriptor pack) {
        return SessionDeltaFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal).setPackPresentations(PackPresentationCollectionOperationProto.newBuilder()
                .setOpType(add()).addEntries(packMessage(pack)).build())
            .build();
    }

    private static SessionDeltaFragmentProto animationDelta(long transferId, int sequence, boolean terminal,
        DefaultAnimationCollectionOperationProto operation) {
        return SessionDeltaFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
            .setFinalFragment(terminal).setDefaultAnimations(operation).build();
    }

    private static CatalogPublicationProto publication(PublicationEntry entry) {
        return CatalogPublicationProto.newBuilder().setModelId(entry.modelId().toString())
            .setContainerId(ProtoBytes.wrap(entry.containerId())).setHierarchyPath(entry.path().value())
            .setRuntimeContentAllowed(entry.runtimeContentAllowed())
            .setAccess(entry.access() == CatalogAccess.PUBLIC ? com.elfmcys.ysm.proto.network.CatalogAccess.PUBLIC
                : com.elfmcys.ysm.proto.network.CatalogAccess.AUTHORIZED)
            .build();
    }

    private static PublicationEntry entry(int model, int container, String path) {
        return new PublicationEntry(new ModelFileIdentity(ModelId.fromHash(hash(model)), hash(container)),
            new HierarchyPath("local:" + path), CatalogAccess.PUBLIC, true);
    }

    private static ModelPackDescriptor pack(String hierarchy) {
        return new ModelPackDescriptor(CatalogRootKind.MODELS,
            "local:" + (hierarchy.endsWith("/") ? hierarchy.substring(0, hierarchy.length() - 1) : hierarchy),
            hierarchy, "", Map.of(), null, "", 0);
    }

    private static PackPresentationProto packMessage(ModelPackDescriptor pack) {
        return PackPresentationProto.newBuilder().setHierarchyPath(pack.hierarchy()).setDisplayName(pack.name())
            .setDescription(pack.description())
            .setCoverHash(pack.coverHash() == null ? ByteBuffer.allocate(0) : ByteBuffer.wrap(pack.coverHash().bytes()))
            .setCoverFormat(pack.coverFormat()).setCoverSize(pack.coverSize()).build();
    }

    private static GrantCollectionOperationProto clear() {
        return GrantCollectionOperationProto.newBuilder().setOpType(CollectionOperationType.CLEAR).build();
    }

    private static CollectionOperationType full() {
        return CollectionOperationType.FULL;
    }

    private static CollectionOperationType add() {
        return CollectionOperationType.ADD;
    }

    private static CollectionOperationType remove() {
        return CollectionOperationType.REMOVE;
    }

    private static Hash256 hash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)marker;
        return new Hash256(bytes);
    }

    private static void assertPending(SessionCollectionPublication.Result result) {
        assertEquals(SessionCollectionPublication.Status.PENDING, result.status());
    }

    private static void assertInvalid(SessionCollectionPublication.Result result) {
        assertEquals(SessionCollectionPublication.Status.INVALID_WIRE, result.status());
    }
}
