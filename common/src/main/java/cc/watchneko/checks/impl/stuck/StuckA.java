package cc.watchneko.checks.impl.stuck;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;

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
        if (!isDetectionEnabled() || player.onGround) return;
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_POSITION || event.getPacketType() == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) {
            long now = System.currentTimeMillis();
            if (lastC03 != 0 && avgPing > 0 && now - lastC03 > avgPing + 250 && !interactedDuringStuck) {
                buffer = Math.max(0, buffer - 1);
            }
            interactedDuringStuck = false;
            lastC03 = now;
        } else if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY
                || event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || event.getPacketType() == PacketType.Play.Client.USE_ITEM) {
            check(event);
        }
    }

    public void check(PacketReceiveEvent event) {
        int currentPing = (player.getTransactionPing() + player.getKeepAlivePing()) / 2;
        if (avgPing <= 0) {
            avgPing = currentPing;
        } else {
            if (!player.isMoving()) return;
            long c03Delay = System.currentTimeMillis() - lastC03;
            if (lastC03 != 0 && c03Delay > avgPing + 250) {
                interactedDuringStuck = true;
                buffer++;
                if (shouldModifyPackets()) {
                    event.setCancelled(true);
                    player.mitigateDamage();
                }
                if (buffer > 3) {
                    flagAndAlert("avg=" + avgPing + "\ncurrent=" + c03Delay);
                }
            }
            avgPing = (avgPing + currentPing) / 2;
        }
    }

}
