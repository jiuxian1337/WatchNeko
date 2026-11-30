package cc.watchneko.checks.impl.crash;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.world.Location;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;

@CheckData(name = "CrashC", description = "Sent non-finite position or rotation")
public class CrashC extends Check implements PacketCheck {
    public CrashC(PlayerData playerData) {
        super(playerData);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) return;

        WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
        Location pos = flying.getLocation();
        boolean invalidPosition = flying.hasPositionChanged()
                && (!Double.isFinite(pos.getX()) || !Double.isFinite(pos.getY()) || !Double.isFinite(pos.getZ()));
        boolean invalidRotation = flying.hasRotationChanged()
                && (!Float.isFinite(pos.getYaw()) || !Float.isFinite(pos.getPitch()));
        if (invalidPosition || invalidRotation) {
            flagAndAlert("xyzYP: " + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ", " + pos.getYaw() + ", " + pos.getPitch());
            player.getSetbackTeleportUtil().executeViolationSetback();
            event.setCancelled(true);
            player.onPacketCancel();
        }
    }
}
