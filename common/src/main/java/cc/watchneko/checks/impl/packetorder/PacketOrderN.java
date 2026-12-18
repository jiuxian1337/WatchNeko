package cc.watchneko.checks.impl.packetorder;

import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.BlockPlaceCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem;

import java.util.EnumSet;

@CheckData(name = "PacketOrderN", experimental = true)
public class PacketOrderN extends BlockPlaceCheck {
    private int invalid;
    private final EnumSet<InteractionHand> usingWithoutPlacing = EnumSet.noneOf(InteractionHand.class);
    private final EnumSet<InteractionHand> placing = EnumSet.noneOf(InteractionHand.class);

    public PacketOrderN(final PlayerData player) {
        super(player);
    }

    @Override
    public void onBlockPlace(BlockPlace place) {
        if (place.isCancelled() || player.gamemode == GameMode.SPECTATOR) return;
        placing.add(place.hand);
        if (usingWithoutPlacing.contains(place.hand)) {
            if (!player.canSkipTicks()) {
                if (flagAndAlert() && shouldModifyPackets() && shouldCancel()) {
                    place.resync();
                }
            } else {
                invalid++;
            }
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (player.gamemode == GameMode.SPECTATOR || player.packetStateData.lastPacketWasTeleport
                || isTickPacket(event.getPacketType())) {
            usingWithoutPlacing.clear();
            placing.clear();
            return;
        }
        if (event.isCancelled()) return;
        if (event.getPacketType() == PacketType.Play.Client.USE_ITEM) {
            recordUse(new WrapperPlayClientUseItem(event).getHand());
        } else if (event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            var packet = new WrapperPlayClientPlayerBlockPlacement(event);
            if (packet.getFace() == BlockFace.OTHER) recordUse(packet.getHand());
        }
    }

    private void recordUse(InteractionHand hand) {
        if (!placing.remove(hand)) usingWithoutPlacing.add(hand);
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
