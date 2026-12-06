package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.session.server.ServerModelSession.AuthoritySnapshot;
import com.elfmcys.ysm.network.dispatch.ResourceDispatchWorker;
import com.elfmcys.ysm.network.dispatch.SessionPublicationPacket;
import com.elfmcys.ysm.network.dispatch.TransportPort;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/**
 * Tracks the last whole view admitted to the connection FIFO. The server thread can coalesce pending authority changes
 * because the client applies each admitted transfer as a unit.
 */
public final class ModelSessionDelivery {
    private final ServerModelSession owner;
    private final ResourceDispatchWorker dispatch;
    private final TransportPort transport;
    private final Consumer<RuntimeException> onFailure;
    private @Nullable AuthoritySnapshot authority;
    private @Nullable AuthoritySnapshot previousAuthority;
    private @Nullable RemotePublicationSnapshot targetView;
    private @Nullable RemotePublicationSnapshot activeBaseline;
    private @Nullable AuthoritySnapshot declineBaseline;
    private boolean authorityPending;
    private Backlog backlog = Backlog.SINGLE_CHANGE;
    private boolean recovering;
    private @Nullable ProtoMessage<?> pendingSelection;

    public ModelSessionDelivery(ServerModelSession owner, ResourceDispatchWorker dispatch, TransportPort transport,
        Consumer<RuntimeException> onFailure) {
        this.owner = owner;
        this.dispatch = dispatch;
        this.transport = transport;
        this.onFailure = onFailure;
    }

    public void setPendingSelection(@Nullable ProtoMessage<?> disposition) {
        pendingSelection = disposition;
    }

    public boolean selectionPending() {
        return pendingSelection != null;
    }

    public boolean publishSelection() {
        if (!send(List.of(pendingSelection), false))
            return false;
        pendingSelection = null;
        return true;
    }

    public boolean authorityPending() {
        return authorityPending;
    }

    /** Called in the server write window after each catalog, grant or content-policy commit. */
    public void authorityCommitted() {
        var current = Objects.requireNonNull(owner.committedPublication());
        if (authority == current)
            return;
        if (activeBaseline != null) {
            if (previousAuthority != null && backlog != Backlog.UNREACHABLE) {
                try {
                    if (SessionCollectionPublication.deliverableChange(project(previousAuthority), targetView(),
                        owner.nextPublicationId()))
                        backlog = Backlog.REACHABLE;
                } catch (SessionCollectionPublication.PublicationCapacityExceeded exceeded) {
                    backlog = Backlog.UNREACHABLE;
                }
            }
            previousAuthority = authority;
        }
        authority = current;
        targetView = null;
        authorityPending = true;
        recovering = false;
    }

    public boolean hasSlot() {
        return dispatch.publicationSlotAvailable(owner, transport);
    }

    /** A true result allows current snapshots to enter this connection's FIFO. */
    public boolean publishAuthority(ServerPlayer recipient) {
        if (!authorityPending)
            return true;
        if (!hasSlot())
            return false;
        var transferId = owner.nextPublicationId();
        if (owner.declined())
            return publishPermissions(transferId);
        var current = targetView();
        if (activeBaseline == null)
            return publishInitial(recipient, current, transferId);
        if (!recovering) {
            try {
                var parts = SessionCollectionPublication.activeFragments(activeBaseline, current, transferId);
                return advanceActive(current, current, parts);
            } catch (SessionCollectionPublication.PublicationCapacityExceeded coalescedExceeded) {
                if (backlog != Backlog.REACHABLE)
                    throw coalescedExceeded;
                if (previousAuthority != null)
                    SessionCollectionPublication.deliverableChange(project(previousAuthority), current, transferId);
                previousAuthority = null;
                recovering = true;
            }
        }
        var next = CatalogRecovery.next(activeBaseline, current, transferId);
        return advanceActive(next.view(), current, next.parts());
    }

    private boolean publishPermissions(long transferId) {
        var current = Objects.requireNonNull(authority);
        var permits = runtimePermissions(current);
        var parts = declineBaseline == null ? RuntimePermissionPublication.fullFragments(permits, transferId)
            : RuntimePermissionPublication.deltaFragments(runtimePermissions(declineBaseline), permits, transferId);
        if (!enqueueAuthority(parts))
            return false;
        declineBaseline = current;
        finishAuthority();
        return true;
    }

    private boolean publishInitial(ServerPlayer recipient, RemotePublicationSnapshot current, long transferId) {
        var initial = new ArrayList<ProtoMessage<?>>(SessionCollectionPublication.fullFragments(current, transferId));
        initial.add(PlayerStateHandler.serverFlags());
        initial.add(PlayerStateHandler.flags(recipient));
        initial.add(PlayerStateHandler.entityInitial(recipient));
        if (pendingSelection != null)
            initial.add(pendingSelection);
        if (!enqueueAuthority(initial))
            return false;
        pendingSelection = null;
        activeBaseline = current;
        finishAuthority();
        return true;
    }

    private boolean advanceActive(RemotePublicationSnapshot admitted, RemotePublicationSnapshot target,
        List<? extends ProtoMessage<?>> parts) {
        if (!enqueueAuthority(parts))
            return false;
        if (admitted.equals(target)) {
            activeBaseline = target;
            finishAuthority();
            return true;
        } else {
            activeBaseline = admitted;
            return false;
        }
    }

    private boolean enqueueAuthority(List<? extends ProtoMessage<?>> parts) {
        if (!parts.isEmpty()) {
            if (!send(parts, false))
                return false;
            owner.allocatePublicationId();
        }
        return true;
    }

    private void finishAuthority() {
        authorityPending = false;
        previousAuthority = null;
        targetView = null;
        backlog = Backlog.SINGLE_CHANGE;
        recovering = false;
    }

    public void close() {
        finishAuthority();
        authority = null;
        activeBaseline = null;
        declineBaseline = null;
        pendingSelection = null;
    }

    private RemotePublicationSnapshot targetView() {
        if (targetView == null)
            targetView = project(Objects.requireNonNull(authority));
        return targetView;
    }

    private RemotePublicationSnapshot project(AuthoritySnapshot snapshot) {
        var animations = activeBaseline == null ? SessionCollectionPublication.defaultAnimations()
            : activeBaseline.defaultAnimations();
        return SessionCollectionPublication.view(snapshot, animations);
    }

    public boolean sendTracking(ProtoMessage<?> message, boolean broadcast) {
        return send(List.of(message), broadcast);
    }

    private boolean send(List<? extends ProtoMessage<?>> messages, boolean broadcast) {
        var packet = new SessionPublicationPacket(messages, onFailure);
        boolean accepted = false;
        try {
            accepted = dispatch.enqueuePublication(owner, transport, packet, broadcast);
            return accepted;
        } finally {
            if (!accepted)
                packet.close();
        }
    }

    private static Map<ModelId, Boolean> runtimePermissions(AuthoritySnapshot snapshot) {
        var permissions = new HashMap<ModelId, Boolean>();
        for (var model : snapshot.catalog().byModelId().keySet())
            permissions.put(model, snapshot.runtimeContentAllowed(model));
        return permissions;
    }

    private enum Backlog {
        SINGLE_CHANGE, REACHABLE, UNREACHABLE
    }
}
