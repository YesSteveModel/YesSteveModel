package com.elfmcys.ysm.model.session.client;

import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication.Animations;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication.Catalog;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication.Change;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication.Grants;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication.Operation;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication.Packs;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.elfmcys.ysm.model.session.client.ClientModelSession.CatalogStatus.APPLIED;
import static com.elfmcys.ysm.model.session.client.ClientModelSession.CatalogStatus.BASELINE_DRIFT;
import static com.elfmcys.ysm.model.session.client.ClientModelSession.CatalogStatus.INVALID;
import static com.elfmcys.ysm.model.session.client.ClientModelSession.RuntimePermission.ABSENT;
import static com.elfmcys.ysm.model.session.client.ClientModelSession.RuntimePermission.ALLOWED;
import static com.elfmcys.ysm.model.session.client.ClientModelSession.RuntimePermission.DENIED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientModelSessionWorldModelUseTest {
    private static final ModelId A = ModelId.parse("fixtures/a");
    private static final ModelId B = ModelId.parse("fixtures/b");
    private static final ModelId C = ModelId.parse("fixtures/c");
    private static final PublicationEntry ALLOWED_A = entry(A, "a", true);
    private static final PublicationEntry ALLOWED_B = entry(B, "b", true);

    @Test
    void revokedUsesStayRevokedAcrossOmissionAndReauthorization() {
        var session = begin();
        try (var retained = session.trackWorldModelUse(A, B, true);
            var sameModel = session.trackWorldModelUse(A, A, false);
            var unrelated = session.trackWorldModelUse(B, B, true)) {
            assertEquals(APPLIED,
                apply(session, false, new Catalog(Change.ADD, List.of(entry(A, "a", false)), List.of())));
            assertEquals(APPLIED, apply(session, false, new Catalog(Change.REMOVE, List.of(), List.of(A))));
            assertEquals(ABSENT, session.worldRuntimePermission(A, true));
            assertTrue(retained.revoked());
            assertTrue(sameModel.revoked());
            assertFalse(unrelated.revoked());

            assertEquals(APPLIED,
                apply(session, true, new Catalog(Change.FULL, List.of(ALLOWED_A, ALLOWED_B), List.of())));
            assertEquals(ALLOWED, session.worldRuntimePermission(A, true));
            try (var freshUse = session.trackWorldModelUse(A, B, true)) {
                assertFalse(freshUse.revoked());
                assertTrue(retained.revoked());
                assertTrue(sameModel.revoked());
            }
        } finally {
            session.close();
        }
    }

    @Test
    void rejectedUpdatesAndOrdinaryOmissionKeepAnExistingUse() {
        var session = begin();
        try (var retained = session.trackWorldModelUse(A, B, true)) {
            var deniedAtOccupiedAddress = new Catalog(Change.ADD, List.of(entry(B, "a", false)), List.of());
            assertEquals(BASELINE_DRIFT, apply(session, false, deniedAtOccupiedAddress));
            var denied = new RemoteCatalogPublication(false,
                List.of(new Catalog(Change.ADD, List.of(entry(B, "b", false)), List.of())));
            assertEquals(INVALID,
                session.applyCatalogPublication(denied, Map.of("unpublished", ALLOWED_A.containerId())).status());
            assertEquals(APPLIED, apply(session, false, new Catalog(Change.REMOVE, List.of(), List.of(A, B))));
            assertEquals(ABSENT, session.worldRuntimePermission(A, true));
            assertEquals(ABSENT, session.worldRuntimePermission(B, true));
            assertFalse(retained.revoked());
        } finally {
            session.close();
        }
    }

    @Test
    void aFullCanRevokeTheRequestedModelWhileAnotherModelIsStillInstalled() {
        var session = begin();
        var released = session.trackWorldModelUse(A, B, true);
        released.close();
        try (var retained = session.trackWorldModelUse(A, B, true);
            var changedRequest = session.trackWorldModelUse(A, B, true)) {
            changedRequest.updateRequested(A);
            assertEquals(APPLIED,
                apply(session, true, new Catalog(Change.FULL, List.of(ALLOWED_A, entry(B, "b", false)), List.of())));
            retained.updateRequested(A);
            assertTrue(retained.revoked());
            assertFalse(changedRequest.revoked());
            assertFalse(released.revoked());
        } finally {
            session.close();
        }
        assertNull(session.trackWorldModelUse(A, B, true));
    }

    @Test
    void theOldUseEndsWithItsConnection() {
        var oldSession = begin();
        var newSession = begin();
        try (var oldUse = oldSession.trackWorldModelUse(A, B, true);
            var newUse = newSession.trackWorldModelUse(A, B, true)) {
            oldSession.close();
            assertTrue(oldUse.revoked());
            assertFalse(newUse.revoked());
        } finally {
            newSession.close();
        }
    }

    @Test
    void declineDeniesOnlyInstalledOrCurrentlyRequestedIdsEvenWhenImmediatelyReauthorized() {
        var session = decline();
        try (var pending = session.trackWorldModelUse(A, A, true); var changed = session.trackWorldModelUse(A, B, true);
            var unrelated = session.trackWorldModelUse(C, C, true)) {
            pending.updateRequested(B);
            changed.updateRequested(C);
            assertFalse(session.applyRuntimePermissions(
                new RemoteRuntimePermissions(false, Map.of(A, false), Set.of(ModelId.parse("fixtures/unknown")))));
            assertFalse(pending.revoked());
            assertFalse(changed.revoked());

            assertTrue(
                session.applyRuntimePermissions(new RemoteRuntimePermissions(false, Map.of(B, false), Set.of())));
            try (var alreadyDenied = session.trackWorldModelUse(A, B, true)) {
                assertTrue(alreadyDenied.revoked());
            }
            assertTrue(session.applyRuntimePermissions(new RemoteRuntimePermissions(false, Map.of(B, true), Set.of())));
            assertEquals(ALLOWED, session.worldRuntimePermission(B, true));
            try (var fresh = session.trackWorldModelUse(A, B, true)) {
                assertTrue(pending.revoked());
                assertFalse(fresh.revoked());
                assertFalse(changed.revoked());
                assertFalse(unrelated.revoked());
            }
        } finally {
            session.close();
        }
    }

    @Test
    void declineAndRetirementGovernServerAssignmentsButKeepLocalUseIndependent() {
        var standalone = new ClientModelSession(SessionMode.LOCAL, false, CatalogSnapshot::empty);
        var oldConnection = decline();
        var replacement = decline();
        assertNull(standalone.trackWorldModelUse(A, A, false));
        assertNull(standalone.trackWorldModelUse(A, A, true));
        assertNull(oldConnection.trackWorldModelUse(A, A, false));
        assertNull(oldConnection.trackWorldModelUse(A, B, false));
        try (var oldUse = oldConnection.trackWorldModelUse(A, B, true);
            var newUse = replacement.trackWorldModelUse(A, A, true)) {
            oldConnection.failProtocol();
            assertTrue(oldUse.revoked());
            assertEquals(DENIED, oldConnection.worldRuntimePermission(A, true));
            assertEquals(ALLOWED, oldConnection.worldRuntimePermission(A, false));
            assertEquals(ALLOWED, standalone.worldRuntimePermission(A, false));
            assertNull(oldConnection.trackWorldModelUse(A, B, true));
            oldUse.updateRequested(C);
            oldConnection.close();
            oldUse.close();
            assertFalse(newUse.revoked());
            replacement.close();
            assertTrue(newUse.revoked());
        } finally {
            standalone.close();
            oldConnection.close();
            replacement.close();
        }
    }

    private static ClientModelSession decline() {
        var session = new ClientModelSession(SessionMode.LOCAL, true, CatalogSnapshot::empty);
        assertFalse(session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false).orElseThrow().accepted());
        assertTrue(session
            .applyRuntimePermissions(new RemoteRuntimePermissions(true, Map.of(A, true, B, true, C, true), Set.of())));
        return session;
    }

    private static ClientModelSession begin() {
        var session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false);
        session.commitAcceptedSession();
        assertEquals(APPLIED, apply(session, true, new Catalog(Change.FULL, List.of(ALLOWED_A, ALLOWED_B), List.of())));
        return session;
    }

    private static ClientModelSession.CatalogStatus apply(ClientModelSession session, boolean full, Catalog catalog) {
        List<Operation> operations =
            full ? List.of(catalog, new Grants(Change.FULL, List.of()), new Packs(Change.FULL, List.of(), List.of()),
                new Animations(Change.FULL, List.of(), List.of())) : List.of(catalog);
        return session.applyCatalogPublication(new RemoteCatalogPublication(full, operations), Map.of()).status();
    }

    private static PublicationEntry entry(ModelId id, String path, boolean allowed) {
        return new PublicationEntry(new ModelFileIdentity(id, new Hash256(new byte[Hash256.SIZE])),
            new HierarchyPath("local:" + path + ".mxc"), CatalogAccess.AUTHORIZED, allowed);
    }
}
