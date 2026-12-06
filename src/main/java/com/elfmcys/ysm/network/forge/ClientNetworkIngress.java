package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import io.netty.util.AttributeKey;
import com.elfmcys.ysm.capability.ClientPlayerStateOwner;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.Connection;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** A channel-local mailbox is also available before Forge delivers LoggingIn. Closing seals that exact connection. */
public final class ClientNetworkIngress {
    private static final AttributeKey<ClientNetworkIngress> KEY = AttributeKey.valueOf("ysm:client_inbound");
    static final int TICK_BUDGET = 64;
    private final ArrayDeque<Inbound> control = new ArrayDeque<>();
    private final ArrayDeque<CompletableFuture<Void>> playerBindings = new ArrayDeque<>();
    private Connection connection;
    private ClientAssetTransfer assets;
    private @Nullable CompletableFuture<Void> hostOrder;
    private @Nullable LocalPlayer boundPlayer;
    private long playerInstanceId;

    private ClientNetworkIngress(Connection connection) {
        this.connection = connection;
    }

    static ClientNetworkIngress open(Connection connection) {
        var existing = forConnection(connection);
        if (existing.matches(connection))
            return existing;
        existing.close();
        var replacement = new ClientNetworkIngress(connection);
        connection.channel().attr(KEY).set(replacement);
        return replacement;
    }

    private synchronized boolean matches(Connection candidate) {
        return connection == candidate;
    }

    private static ClientNetworkIngress forConnection(Connection connection) {
        var slot = connection.channel().attr(KEY);
        var existing = slot.get();
        if (existing != null)
            return existing;
        var candidate = new ClientNetworkIngress(connection);
        existing = slot.setIfAbsent(candidate);
        return existing == null ? candidate : existing;
    }

    public static void submit(Connection connection, Consumer<ClientConnectionProtocol> event) {
        forConnection(connection).offer(connection, event);
    }

    static void awaitHostOrder(Connection source, CompletableFuture<Void> action) {
        var inbox = forConnection(source);
        synchronized (inbox) {
            if (inbox.connection == source)
                inbox.hostOrder = action;
        }
    }

    public static void awaitPlayerBinding(Connection source) {
        var inbox = forConnection(source);
        synchronized (inbox) {
            if (inbox.connection == source) {
                var applied = new CompletableFuture<Void>();
                inbox.playerBindings.addLast(applied);
                inbox.hostOrder = applied;
            }
        }
    }

    public static void applyPlayerBinding(Connection source, LocalPlayer player) {
        var inbox = forConnection(source);
        synchronized (inbox) {
            if (inbox.connection != source)
                return;
            inbox.boundPlayer = player;
            if (inbox.playerInstanceId >= 0)
                inbox.playerInstanceId = inbox.playerInstanceId == Long.MAX_VALUE ? -1 : inbox.playerInstanceId + 1;
            // Vanilla executes these host tasks in the order in which the connection received them.
            var applied = inbox.playerBindings.pollFirst();
            if (applied != null)
                applied.complete(null);
        }
    }

    public static long playerInstanceId(LocalPlayer player) {
        var inbox = forConnection(player.connection.getConnection());
        return inbox.boundPlayer == player ? inbox.playerInstanceId : 0;
    }

    static void submitState(Connection connection, ProtoMessage<?> message, StateAction action) {
        forConnection(connection).offer(connection, protocol -> {
            var trace = RuntimeTrace.client().context();
            protocol.playerState(message, trace, owner -> action.accept(protocol, owner, trace));
        });
    }

    @FunctionalInterface
    interface StateAction {
        void accept(ClientConnectionProtocol protocol, ClientPlayerStateOwner owner, TraceContext trace);
    }

    private synchronized void offer(Connection source, Consumer<ClientConnectionProtocol> event) {
        if (connection == source)
            control.addLast(new Inbound(event, hostOrder));
    }

    private synchronized @Nullable Inbound poll() {
        var head = control.peekFirst();
        // The host task can still be queued when the client tick first sees a dependent message.
        if (head != null && head.hostOrder() != null && !head.hostOrder().isDone())
            return null;
        return control.pollFirst();
    }

    void drain(ClientConnectionProtocol target) {
        for (int i = 0; i < TICK_BUDGET; i++) {
            var event = poll();
            if (event == null)
                return;
            try {
                if (event.hostOrder() != null)
                    event.hostOrder().join();
                event.action().accept(target);
            } catch (RuntimeException invalid) {
                com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Rejected a client inbound event", invalid);
                target.failProtocolSession();
            }
        }
    }

    synchronized void bind(ClientAssetTransfer transfer) {
        if (connection != null)
            assets = transfer;
    }

    static void receive(Connection connection, ProtoMessage<?> message, Consumer<ClientAssetTransfer> event) {
        var inbox = forConnection(connection);
        var transfer = inbox.assets(connection);
        if (transfer != null)
            event.accept(transfer);
        else
            NetworkTrace.dropped(RuntimeTrace.client().context(), MessageDirection.SERVER_TO_CLIENT, message,
                "missing-asset-owner");
    }

    private synchronized ClientAssetTransfer assets(Connection source) {
        return connection == source ? assets : null;
    }

    synchronized void close() {
        connection = null;
        assets = null;
        hostOrder = null;
        playerBindings.clear();
        boundPlayer = null;
        control.clear();
    }

    private record Inbound(Consumer<ClientConnectionProtocol> action, @Nullable CompletableFuture<Void> hostOrder) {
    }
}
