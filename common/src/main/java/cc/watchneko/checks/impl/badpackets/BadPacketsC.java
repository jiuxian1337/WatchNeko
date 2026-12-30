package cc.watchneko.checks.impl.badpackets;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;

@CheckData(name = "BadPacketsC", description = "Interacted with self")
public class BadPacketsC extends Check implements PacketCheck {
    public BadPacketsC(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        int targetId;
        if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            targetId = new WrapperPlayClientInteractEntity(event).getEntityId();
        } else if (event.getPacketType() == PacketType.Play.Client.ATTACK) {
            targetId = new WrapperPlayClientAttack(event).getEntityId();
        } else {
            return;
        }
        if (player.gamemode == GameMode.SPECTATOR) return;
        if (targetId == player.entityID) {
            // Instant ban
            if (flagAndAlert() && shouldModifyPackets()) {
                event.setCancelled(true);
                player.onPacketCancel();
            }
        }
    }
}
