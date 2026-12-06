package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.dispatch.SendResult;
import com.elfmcys.ysm.network.dispatch.TransportPort;
import com.elfmcys.ysm.network.frame.OutboundFrame;
import net.minecraft.network.Connection;

import java.util.Objects;

/** Netty-specific pressure and submission details kept behind TransportPort. */
public final class ForgeTransportPort implements TransportPort {
    private final Connection connection;

    public ForgeTransportPort(Connection connection) {
        this.connection = Objects.requireNonNull(connection, "connection");
    }

    @Override
    public boolean isOpen() {
        return connection.isConnected();
    }

    @Override
    public boolean isWritable() {
        return isOpen() && connection.channel().isWritable();
    }

    @Override
    public long highWatermarkBytes() {
        return connection.channel().config().getWriteBufferHighWaterMark();
    }

    @Override
    public long pendingBytes() {
        var outbound = connection.channel().unsafe().outboundBuffer();
        return outbound == null ? 0 : outbound.totalPendingWriteBytes();
    }

    @Override
    public SendResult trySend(OutboundFrame frame) {
        if (!isOpen()) {
            return SendResult.FAILED;
        }
        try {
            NetworkHandler.sendFrameToClient(connection, frame);
            return SendResult.SUCCESS;
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.debug("Forge transport rejected a model frame", failure);
            return SendResult.PERMANENT_FAILURE;
        }
    }
}
