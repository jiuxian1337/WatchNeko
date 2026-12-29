package cc.watchneko.checks.impl.stuck;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;

@CheckData(name = "StuckA")
public final class StuckA extends Check implements PacketCheck {

    private long lastC03;
    private int avgPing;
    private boolean interactedDuringStuck;

    public StuckA(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || event.isCancelled()) return;
        PacketTypeCommon type = event.getPacketType();
        if (WrapperPlayClientPlayerFlying.isFlying(type)
                || type == PacketType.Play.Client.CLIENT_TICK_END
                || type == PacketType.Play.Client.VEHICLE_MOVE) {
            long now = System.currentTimeMillis();
            if (!player.onGround && lastC03 != 0 && avgPing > 0 && now - lastC03 > avgPing + 250 && !interactedDuringStuck) {
                buffer = Math.max(0, buffer - 1);
            }
            interactedDuringStuck = false;
            lastC03 = now;
        } else if (!player.onGround && (type == PacketType.Play.Client.INTERACT_ENTITY
                || type == PacketType.Play.Client.ATTACK
                || type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || type == PacketType.Play.Client.USE_ITEM)) {
            check(event);
        }
    }

    public void check(PacketReceiveEvent event) {
        if (player.inVehicle() || player.isFlying || player.gamemode == GameMode.SPECTATOR
                || player.packetStateData.lastPacketWasTeleport
                || player.getSetbackTeleportUtil().shouldBlockMovement()
                || player.canSkipTicks()) {
            return;
        }
        int currentPing = (player.getTransactionPing() + player.getKeepAlivePing()) / 2;
        if (avgPing <= 0) {
            avgPing = currentPing;
        } else {
            if (!player.isMoving()) return;
            long c03Delay = System.currentTimeMillis() - lastC03;
            if (lastC03 != 0 && c03Delay > avgPing + 250) {
                interactedDuringStuck = true;
                if (++buffer > 3 && flagAndAlert("avg=" + avgPing + "\ncurrent=" + c03Delay)) {
                    if (shouldModifyPackets()) {
                        event.setCancelled(true);
                        player.mitigateDamage();
                    }
                }
            }
            avgPing = (avgPing + currentPing) / 2;
        }
    }

}
