package cc.watchneko.checks.impl.crash;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;

import java.util.concurrent.TimeUnit;

@CheckData(name = "CrashJ", description = "Book edit rate and packet size", experimental = true, setback = -1)
public final class CrashJ extends ExperimentalCrashCheck {
    private volatile Limits limits;

    public CrashJ(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        int maxEdits = setting(config, "max-edits-per-second", 10, 1000);
        int maxBytes = setting(config, "max-edit-bytes", 98304, 2 * 1024 * 1024);
        long minEditInterval = TimeUnit.MILLISECONDS.toNanos(Math.max(0,
                Math.min(5000, config.getIntElse("CrashJ.min-edit-interval-ms", 100))));
        limits = new Limits(maxBytes, editRate(maxEdits, minEditInterval));
    }

    static RateWindow editRate(int maxEdits, long minEditInterval) {
        if (minEditInterval * maxEdits <= TimeUnit.SECONDS.toNanos(1)) return new RateWindow(maxEdits);
        int burst = (int) Math.max(2, TimeUnit.SECONDS.toNanos(2) / minEditInterval);
        return new RateWindow(1, minEditInterval, burst);
    }

    @Override
    void checkPacket(PacketReceiveEvent event) {
        Limits current = limits;
        int bytes;
        if (event.getPacketType() == PacketType.Play.Client.EDIT_BOOK) {
            bytes = ByteBufHelper.readableBytes(event.getByteBuf());
        } else if (event.getPacketType() == PacketType.Play.Client.PLUGIN_MESSAGE
                && event.getServerVersion().isOlderThan(ServerVersion.V_1_13)) {
            var message = InboundPluginMessage.read(event);
            if (message == null || !isLegacyBookChannel(message.channel())) return;
            bytes = message.size();
            if (bytes > InboundPluginMessage.MAX_PAYLOAD_BYTES) {
                reject(event, "book-payload-size bytes=" + bytes);
                return;
            }
        } else {
            return;
        }

        if (bytes > current.maxBytes()) {
            restrict(event, "book-size bytes=" + bytes);
            return;
        }
        limit(event, current.edits(), System.nanoTime(), 1, "book-edit-rate");
    }

    static boolean isLegacyBookChannel(String channel) {
        return "MC|BEdit".equals(channel) || "MC|BSign".equals(channel);
    }

    private record Limits(int maxBytes, RateWindow edits) {}
}
