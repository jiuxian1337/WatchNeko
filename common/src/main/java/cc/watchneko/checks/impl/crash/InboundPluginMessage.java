package cc.watchneko.checks.impl.crash;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;

record InboundPluginMessage(String channel, Object payload) {
    // Both PacketEvents serverbound plugin-message wrappers enforce this limit.
    static final int MAX_PAYLOAD_BYTES = 32767;

    static InboundPluginMessage read(PacketReceiveEvent event) {
        ServerVersion version = event.getServerVersion();
        Object payload = ByteBufHelper.duplicate(event.getByteBuf());
        var reader = PacketWrapper.createUniversalPacketWrapper(payload, version);
        try {
            String channel = version.isOlderThan(ServerVersion.V_1_13) ? reader.readString(20) : reader.readString();
            if (version.isOlderThanOrEquals(ServerVersion.V_1_7_10)) reader.readShort();
            return new InboundPluginMessage(channel, payload);
        } catch (RuntimeException invalidHeader) {
            return null;
        }
    }

    int size() {
        return ByteBufHelper.readableBytes(payload);
    }

    byte[] data() {
        byte[] data = new byte[size()];
        ByteBufHelper.readBytes(ByteBufHelper.duplicate(payload), data);
        return data;
    }
}
