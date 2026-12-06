package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.proto.network.RuntimePermissionFragmentProto;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static com.elfmcys.ysm.model.session.client.ClientModelSession.RuntimePermission.*;
import static com.elfmcys.ysm.network.forge.RuntimePermissionPublication.Status.COMPLETE;
import static com.elfmcys.ysm.network.forge.RuntimePermissionPublication.Status.INVALID_WIRE;
import static org.junit.jupiter.api.Assertions.*;

class RuntimePermissionPublicationWireTest {
    @Test
    void declineInstallsOnlyCompletedPermissionsAndKeepsLocalSelectionIndependent() throws Exception {
        var session = new ClientModelSession(SessionMode.LOCAL, true, CatalogSnapshot::empty);
        assertFalse(session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false).orElseThrow().accepted());
        var receiver = new RuntimePermissionPublication.Receiver();
        var a = ModelId.parse("zz/a");
        var b = ModelId.parse("zz/b");
        var c = ModelId.parse("x/a");
        var absent = ModelId.parse("models/absent");
        var initial = new HashMap<ModelId, Boolean>();
        initial.put(a, true);
        initial.put(b, false);
        initial.put(c, true);
        for (int i = 0; i < RuntimePermissionPublication.CHANGES_PER_FRAGMENT - 2; i++) {
            initial.put(ModelId.parse("x".repeat(32) + "/" + "y".repeat(32) + "@1.0.0+"
                + String.format(java.util.Locale.ROOT, "%03d", i) + "z".repeat(119)), true);
        }
        var full = RuntimePermissionPublication.fullFragments(initial, 1);
        assertEquals(2, full.size());
        assertTrue(full.stream().allMatch(fragment -> fragment.getSerializedSize() < FrameCodec.MAX_BODY_BYTES));
        assertEquals(RuntimePermissionPublication.Status.PENDING, roundTrip(receiver, full.get(0)).status());
        assertEquals(PENDING, session.worldRuntimePermission(a, true));
        assertEquals(ALLOWED, session.worldRuntimePermission(a, false));
        var complete = roundTrip(receiver, full.get(1));
        assertEquals(COMPLETE, complete.status());
        assertTrue(session.applyRuntimePermissions(complete.publication()));
        assertEquals(ALLOWED, session.worldRuntimePermission(a, true));
        assertEquals(DENIED, session.worldRuntimePermission(b, true));
        assertEquals(ABSENT, session.worldRuntimePermission(absent, true));
        assertFalse(session.businessActive());

        try (var omitted = session.trackWorldModelUse(a, a, true);
            var denied = session.trackWorldModelUse(c, c, true)) {
            var current = Map.of(b, true, c, false);
            var delta = RuntimePermissionPublication.deltaFragments(initial, current, 2);
            assertEquals(2, delta.size());
            assertTrue(delta.get(0).entries().stream()
                .anyMatch(entry -> entry.modelId().equals(c.toString()) && !entry.allowed()));
            assertEquals(RuntimePermissionPublication.Status.PENDING, roundTrip(receiver, delta.get(0)).status());
            assertEquals(ALLOWED, session.worldRuntimePermission(a, true));
            assertEquals(DENIED, session.worldRuntimePermission(b, true));
            assertFalse(denied.revoked());
            complete = roundTrip(receiver, delta.get(1));
            assertEquals(COMPLETE, complete.status());
            assertTrue(session.applyRuntimePermissions(complete.publication()));
            assertEquals(ABSENT, session.worldRuntimePermission(a, true));
            assertEquals(ALLOWED, session.worldRuntimePermission(b, true));
            assertFalse(omitted.revoked());
            assertTrue(denied.revoked());
            assertTrue(RuntimePermissionPublication.deltaFragments(current, current, 3).isEmpty());

            session.failProtocol();
            assertTrue(omitted.revoked());
            assertEquals(DENIED, session.worldRuntimePermission(b, true));
            assertEquals(ALLOWED, session.worldRuntimePermission(b, false));
            assertEquals(ClientModelSession.State.LOCAL, session.state());
            assertFalse(session.applyRuntimePermissions(complete.publication()));
        } finally {
            session.close();
        }
    }

    @Test
    void receiverRejectsGapsAndConflictingChanges() throws Exception {
        var a = ModelId.parse("models/a");
        var receiver = new RuntimePermissionPublication.Receiver();
        var full = RuntimePermissionPublication.fullFragments(Map.of(), 1).get(0);
        assertEquals(COMPLETE, roundTrip(receiver, full).status());
        var allowed = RuntimePermissionPublication.deltaFragments(Map.of(), Map.of(a, true), 2).get(0);
        assertEquals(INVALID_WIRE, roundTrip(receiver, allowed.toBuilder().setSequence(1).build()).status());
        assertEquals(INVALID_WIRE,
            roundTrip(receiver, allowed.toBuilder().addRemovedModelIds(a.toString()).build()).status());
        assertEquals(INVALID_WIRE, roundTrip(receiver, full.toBuilder().setTransferId(2).build()).status());
    }

    @Test
    void activePermissionComesFromPublicationBeforeActivation() {
        var session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        assertTrue(session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false).orElseThrow().accepted());
        session.commitAcceptedSession();
        var a = ModelId.parse("models/a");
        var id = new ModelFileIdentity(a, new Hash256(new byte[Hash256.SIZE]));
        var path = new HierarchyPath("global:model.mxc");
        var entry = new PublicationEntry(id, path, CatalogAccess.AUTHORIZED, false);
        session.publishFull(new RemotePublicationSnapshot(Map.of(a, entry), Set.of(), List.of(), Map.of()));
        assertEquals(DENIED, session.worldRuntimePermission(a, true));
        assertEquals(DENIED, session.worldRuntimePermission(a, false));
        var allowed = new PublicationEntry(id, path, CatalogAccess.AUTHORIZED, true);
        session.publishPublication(new RemotePublicationSnapshot(Map.of(a, allowed), Set.of(), List.of(), Map.of()));
        assertInstanceOf(ActivationSnapshot.Pending.class, session.activationSnapshot().orElseThrow().entries().get(a));
        assertEquals(ALLOWED, session.worldRuntimePermission(a, true));
        session.publishPublication(new RemotePublicationSnapshot(Map.of(), Set.of(), List.of(), Map.of()));
        assertEquals(ABSENT, session.worldRuntimePermission(a, true));
    }

    private static RuntimePermissionPublication.Result roundTrip(RuntimePermissionPublication.Receiver receiver,
        RuntimePermissionFragmentProto fragment) throws Exception {
        return receiver.accept(RuntimePermissionFragmentProto.parseFrom(fragment.toByteArray()));
    }
}
