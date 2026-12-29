package cc.watchneko.checks.impl.badpackets;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;

@CheckData(name = "BadPacketsV", description = "Did not move far enough", experimental = true)
public class BadPacketsV extends Check implements PacketCheck {
    private int noReminderTicks;
    private Vector3d previousPosition;
    private long lastTeleport;

    public BadPacketsV(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        var type = event.getPacketType();
        if (lastTeleport != player.lastServerTeleport || player.packetStateData.lastPacketWasTeleport
                || player.inVehicle() || player.gamemode == GameMode.SPECTATOR || player.isInBed
                || event.isCancelled() && WrapperPlayClientPlayerFlying.isFlying(type)) {
            lastTeleport = player.lastServerTeleport;
            previousPosition = null;
            noReminderTicks = 0;
            return;
        }
        if (event.isCancelled() || player.canSkipTicks() || player.serverTickFrozen
                || player.getClientVersion() != event.getServerVersion().toClientVersion() || !isTickPacket(type)) {
            return;
        }
        if (type == PacketType.Play.Client.PLAYER_POSITION || type == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) {
            Vector3d position = new WrapperPlayClientPlayerFlying(event).getLocation().getPosition();
            int reminderTicks = player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8) ? 20 : 19;
            if (previousPosition != null && noReminderTicks < reminderTicks
                    && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(1)) {
                double deltaSq = position.distanceSquared(previousPosition);
                double threshold = player.getMovementThreshold();
                if (deltaSq <= threshold * threshold) flagAndAlert("delta=" + Math.sqrt(deltaSq));
            }
            previousPosition = position;
            noReminderTicks = 0;
        } else {
            noReminderTicks++;
        }
    }
}
