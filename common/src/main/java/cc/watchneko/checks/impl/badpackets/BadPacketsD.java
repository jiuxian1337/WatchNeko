package cc.watchneko.checks.impl.badpackets;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;

@CheckData(name = "BadPacketsD", description = "Impossible pitch")
public class BadPacketsD extends Check implements PacketCheck {
    public BadPacketsD(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled() || player.packetStateData.lastPacketWasTeleport
                || event.getPacketType() != PacketType.Play.Client.PLAYER_ROTATION
                && event.getPacketType() != PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) return;

        final float pitch = new WrapperPlayClientPlayerFlying(event).getLocation().getPitch();
        if (Math.abs(pitch) <= 90) return;

        final BadPacketsZ invalid = player.checkManager.getRotationCheck(BadPacketsZ.class);
        final Check check = invalid.handlesInvalidPitch() ? invalid : this;
        if (check.isEnabled() && check.flagAndAlert("pitch=" + pitch) && check.shouldModifyPackets()) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
    }
}
