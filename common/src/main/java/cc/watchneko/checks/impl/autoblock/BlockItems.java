package cc.watchneko.checks.impl.autoblock;

import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem;
import org.jetbrains.annotations.Nullable;

final class BlockItems {
    private static final boolean SERVER_HAS_OFFHAND =
            PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_9);

    private BlockItems() {}

    @Nullable
    static InteractionHand useItemHand(PacketReceiveEvent event) {
        var type = event.getPacketType();
        if (type == PacketType.Play.Client.USE_ITEM) {
            return SERVER_HAS_OFFHAND ? new WrapperPlayClientUseItem(event).getHand() : InteractionHand.MAIN_HAND;
        }
        if (type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            var place = new WrapperPlayClientPlayerBlockPlacement(event);
            if (place.getFace() == BlockFace.OTHER) {
                return SERVER_HAS_OFFHAND ? place.getHand() : InteractionHand.MAIN_HAND;
            }
        }
        return null;
    }

    static boolean isSwordBlock(PlayerData player, InteractionHand hand) {
        if (hand != InteractionHand.MAIN_HAND) return false;
        if (SERVER_HAS_OFFHAND && player.getClientVersion().isNewerThan(ClientVersion.V_1_8)) return false;
        ItemStack stack = player.inventory.getItemInHand(hand);
        return stack != null && !stack.isEmpty() && stack.getType().hasAttribute(ItemTypes.ItemAttribute.SWORD);
    }

    static boolean useHandIsNativeOffhand(PlayerData player) {
        return SERVER_HAS_OFFHAND && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_9);
    }

    static boolean isShieldBlock(PlayerData player, InteractionHand hand) {
        if (player.getClientVersion().isOlderThan(ClientVersion.V_1_9)) return false;
        ItemStack stack = player.inventory.getItemInHand(hand);
        if (stack == null || stack.isEmpty()) return false;
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_5)) {
            var blocksAttacks = stack.getComponentOr(ComponentTypes.BLOCKS_ATTACKS, null);
            return blocksAttacks != null && blocksAttacks.getBlockDelaySeconds() <= 0.25f;
        }
        return stack.getType() == ItemTypes.SHIELD;
    }
}
