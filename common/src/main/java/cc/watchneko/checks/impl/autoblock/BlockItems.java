package cc.watchneko.checks.impl.autoblock;

import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemType;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem;
import org.jetbrains.annotations.Nullable;

final class BlockItems {
    private BlockItems() {
    }

    /**
     * Returns the hand used by an incoming item-use packet, or {@code null} if the packet is not a bare item use.
     */
    @Nullable
    static InteractionHand useItemHand(PacketReceiveEvent event) {
        var type = event.getPacketType();
        if (type == PacketType.Play.Client.USE_ITEM) {
            return serverHasOffhand()
                    ? new WrapperPlayClientUseItem(event).getHand()
                    : InteractionHand.MAIN_HAND;
        }
        if (type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            var placement = new WrapperPlayClientPlayerBlockPlacement(event);
            if (placement.getFace() == BlockFace.OTHER) {
                return serverHasOffhand() ? placement.getHand() : InteractionHand.MAIN_HAND;
            }
        }
        return null;
    }

    static boolean isBlockingItem(PlayerData player, InteractionHand hand) {
        return isSwordBlock(player, hand) || isShieldBlock(player, hand);
    }

    static boolean isSwordBlock(PlayerData player, InteractionHand hand) {
        if (hand != InteractionHand.MAIN_HAND) return false;
        ItemStack stack = player.inventory.getItemInHand(hand);
        if (stack == null || stack.isEmpty()) return false;
        ItemType type = stack.getType();
        if (type == null || !type.hasAttribute(ItemTypes.ItemAttribute.SWORD)) return false;
        return player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8)
                || PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_9);
    }

    static boolean isShieldBlock(PlayerData player, InteractionHand hand) {
        if (player.getClientVersion().isOlderThan(ClientVersion.V_1_9)) return false;
        ItemStack stack = player.inventory.getItemInHand(hand);
        if (stack == null || stack.isEmpty()) return false;
        ItemType type = stack.getType();
        if (type == ItemTypes.SHIELD) return true;
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_5)) {
            return stack.getComponentOr(ComponentTypes.BLOCKS_ATTACKS, null) != null;
        }
        return false;
    }

    private static boolean serverHasOffhand() {
        return PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_9);
    }
}
