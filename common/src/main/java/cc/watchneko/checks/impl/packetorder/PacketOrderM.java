package cc.watchneko.checks.impl.packetorder;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PostPredictionCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem;

import java.util.EnumSet;

@CheckData(name = "PacketOrderM", experimental = true)
public class PacketOrderM extends Check implements PostPredictionCheck {
    private int invalid;
    private final EnumSet<InteractionHand> usingWithoutInteract = EnumSet.noneOf(InteractionHand.class);
    private final EnumSet<InteractionHand> interacting = EnumSet.noneOf(InteractionHand.class);

    public PacketOrderM(final PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (player.gamemode == GameMode.SPECTATOR || player.packetStateData.lastPacketWasTeleport
                || isTickPacket(event.getPacketType())) {
            usingWithoutInteract.clear();
            interacting.clear();
            return;
        }
        if (event.isCancelled()) return;
        if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            var packet = new WrapperPlayClientInteractEntity(event);
            if (packet.getAction() != WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                InteractionHand hand = packet.getHand();
                interacting.add(hand);
                if (usingWithoutInteract.contains(hand)) {
                    if (!player.canSkipTicks()) {
                        if (flagAndAlert() && shouldModifyPackets()) {
                            event.setCancelled(true);
                            player.onPacketCancel();
                        }
                    } else {
                        invalid++;
                    }
                }
            }
        }

        if (event.getPacketType() == PacketType.Play.Client.USE_ITEM) {
            recordUse(new WrapperPlayClientUseItem(event).getHand());
        } else if (event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            var packet = new WrapperPlayClientPlayerBlockPlacement(event);
            if (packet.getFace() == BlockFace.OTHER) recordUse(packet.getHand());
        }
    }

    private void recordUse(InteractionHand hand) {
        if (!interacting.remove(hand)) usingWithoutInteract.add(hand);
    }

    @Override
    public void onPredictionComplete(PredictionComplete predictionComplete) {
        if (!player.canSkipTicks()) return;

        if (player.isTickingReliablyFor(3)) {
            for (; invalid >= 1; invalid--) {
                flagAndAlert();
            }
        }

        invalid = 0;
    }
}
