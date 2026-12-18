package cc.watchneko.checks.impl.crash;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUpdateSign;

@CheckData(name = "CrashP", description = "Sign text byte limit", experimental = true, setback = -1)
public final class CrashP extends ExperimentalCrashCheck {
    private static final int PROTOCOL_LINE_LENGTH = 384;
    private static final int MAX_LINE_BYTES = PROTOCOL_LINE_LENGTH * 3;
    private int maxLineBytes;

    public CrashP(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        int configured = setting(config, "max-sign-line-bytes", MAX_LINE_BYTES, MAX_LINE_BYTES);
        maxLineBytes = signLineBudget(configured);
    }

    static int signLineBudget(int configured) {
        // Older configs shipped the protocol's UTF-16 limit in the byte-budget setting.
        return configured == PROTOCOL_LINE_LENGTH ? MAX_LINE_BYTES : configured;
    }

    @Override
    void checkPacket(PacketReceiveEvent event) {
        if (event.getPacketType() != PacketType.Play.Client.UPDATE_SIGN) return;
        String[] lines = new WrapperPlayClientUpdateSign(event).getTextLines();
        for (String line : lines) {
            int bytes = utf8Bytes(line);
            if (bytes > MAX_LINE_BYTES) {
                reject(event, "sign-line-size bytes=" + bytes);
                return;
            }
            if (bytes > maxLineBytes) {
                restrict(event, "sign-line-budget bytes=" + bytes);
                return;
            }
        }
    }
}
