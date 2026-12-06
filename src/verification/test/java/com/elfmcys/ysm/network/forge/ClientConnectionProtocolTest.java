package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.capability.ClientPlayerStateOwner;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.*;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication;
import com.elfmcys.ysm.model.session.client.RemoteRuntimePermissions;
import com.elfmcys.ysm.model.session.client.state.*;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.proto.network.PreviewAvailableProto;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ClientConnectionProtocolTest {
    private static final class Host implements AutoCloseable, ClientConnectionProtocol.Events {
        final Channel channel;
        final Connection connection;
        final ClientModelSession session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        final ClientConnectionProtocol protocol;

        Host() {
            this(new EmbeddedChannel());
        }

        Host(Channel channel) {
            this.channel = channel;
            connection = new Connection(PacketFlow.CLIENTBOUND) {
                @Override
                public Channel channel() {
                    return channel;
                }
            };
            protocol = new ClientConnectionProtocol(connection, this);
            protocol.openCatalog();
        }

        public Optional<ClientModelSession.Response> hello(String version, boolean syncRoaming) {
            return session.onServerHello(version, syncRoaming);
        }

        public void acceptSent() {
            session.commitAcceptedSession();
        }

        public void catalogPublication(long transferId, RemoteCatalogPublication publication) {
            fail("Unexpected publication");
        }

        public void invalidCatalogWire() {
            fail("Unexpected catalog failure");
        }

        public void runtimePermissions(RemoteRuntimePermissions publication) {
            fail("Unexpected runtime permissions");
        }

        public void startPreviewRepair() {
            fail("Unexpected preview batch");
        }

        public void previewAvailable(ModelFileIdentity identity) {
            session.invalidatePreview(identity);
        }

        public ClientPlayerStateOwner playerState() {
            return null;
        }

        public ClientPlayerStateOwner entityModels() {
            return null;
        }

        public void serverFlags(boolean allowed) {
            fail("Unexpected server flags");
        }

        public void protocolFailed() {
            session.failProtocol();
            protocol.closeCatalog();
        }

        @Override
        public void close() {
            protocol.close();
            session.close();
            channel.close();
        }
    }

    @Test
    void keepsLaterBusinessInFifoUntilTheHostPairingActionHasRun() {
        try (var host = new Host()) {
            var applied = new ArrayList<Integer>();
            var awaitingMarker = new CompletableFuture<Void>();
            ClientNetworkIngress.submit(host.connection, ignored -> applied.add(1));
            ClientNetworkIngress.awaitHostOrder(host.connection, awaitingMarker);
            ClientNetworkIngress.submit(host.connection, ignored -> applied.add(2));
            ClientNetworkIngress.submit(host.connection, ignored -> applied.add(3));

            host.protocol.tick();
            assertEquals(List.of(1), applied);
            awaitingMarker.complete(null);
            host.protocol.tick();
            assertEquals(List.of(1, 2, 3), applied);
        }
    }

    @Test
    void blockedChannelCannotBorrowAReplacementOrDeliverAnOldPreviewNotice() {
        try (var old = new Host(); var next = new Host()) {
            var hash = new Hash256(new byte[32]);
            var id = new ModelFileIdentity(ModelId.fromHash(hash), hash);
            next.hello(ProtocolVersion.TRANSPORT_VERSION, false);
            next.acceptSent();
            next.session.publishFull(new RemotePublicationSnapshot(
                List.of(new PublicationEntry(id, new HierarchyPath("local:fixture"), CatalogAccess.PUBLIC, true)),
                Set.of(), List.of(), Map.of()));
            var revision = next.session.observePreview(id).orElseThrow();
            assertTrue(next.session.completePreviewAbsent(revision));
            var notice = PreviewAvailableProto.newBuilder().setModelId(id.modelId().toString())
                .setContainerId(ByteBuffer.wrap(hash.bytes())).build();
            for (int i = 0; i < ClientNetworkIngress.TICK_BUDGET + 10; i++)
                ClientNetworkIngress.submit(old.connection, ignored -> fail("retired queue was consumed"));
            old.protocol.close();
            var oldTrace = RuntimeTrace.client().context();
            ClientNetworkIngress.submit(old.connection, owner -> owner.acceptPreviewAvailable(notice, oldTrace));
            old.protocol.tick();
            next.protocol.tick();
            assertTrue(next.session.previewAbsent(id));
            var nextTrace = RuntimeTrace.client().context();
            ClientNetworkIngress.submit(next.connection, owner -> owner.acceptPreviewAvailable(notice, nextTrace));
            next.protocol.tick();
            assertFalse(next.session.previewAbsent(id));
            assertFalse(next.session.completePreviewAbsent(revision));
            ClientNetworkIngress.submit(next.connection,
                owner -> owner.acceptPreviewAvailable(PreviewAvailableProto.newBuilder().build(), nextTrace));
            next.protocol.tick();
            assertEquals(ClientModelSession.State.INTRINSIC_DEFAULT_ONLY, next.session.state());
        }
    }

    @Test
    void twoConnectionIdentitiesOnOneChannelCannotShareControlAdmission() {
        try (var original = new Host()) {
            var received = new AtomicInteger();
            var alias = new Connection(PacketFlow.CLIENTBOUND) {
                @Override
                public Channel channel() {
                    return original.channel;
                }
            };
            ClientNetworkIngress.submit(alias, ignored -> received.incrementAndGet());
            original.protocol.tick();
            assertEquals(0, received.get());
            original.protocol.close();
            try (var replacement = new Host(original.channel)) {
                ClientNetworkIngress.submit(original.connection, ignored -> received.addAndGet(10));
                ClientNetworkIngress.submit(replacement.connection, ignored -> received.incrementAndGet());
                replacement.protocol.tick();
                assertEquals(1, received.get());
            }
        }
    }
}
