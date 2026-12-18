package cc.watchneko.checks.impl.badpackets;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3f;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;

@CheckData(name = "BadPacketsU", description = "Sent impossible use item packet", experimental = true)
public class BadPacketsU extends Check implements PacketCheck {
    public BadPacketsU(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            final WrapperPlayClientPlayerBlockPlacement packet = new WrapperPlayClientPlayerBlockPlacement(event);
            // BlockFace.OTHER is USE_ITEM for pre 1.9
            if (packet.getFace() == BlockFace.OTHER) {
                final ClientVersion clientVersion = player.getClientVersion();
                final boolean failedItemCheck = clientVersion.isOlderThan(ClientVersion.V_1_9)
                        && packet.getItemStack().filter(this::isEmpty).isPresent()
                        // Legacy air use acts on the held slot even when the packet's copy is empty.
                        && player.inventory.getItemInHand(packet.getHand()).isEmpty();

                final Vector3i pos = packet.getBlockPosition();
                final Vector3f cursor = packet.getCursorPosition();

                if (failedItemCheck
                        || !isValidUsePosition(pos, packet.getServerVersion(), clientVersion)
                        || cursor.x != 0
                        || cursor.y != 0
                        || cursor.z != 0
                        || packet.getSequence() != 0
                ) {
                    final String verbose = String.format(
                            "xyz=%s, %s, %s, cursor=%s, %s, %s, item=%s, sequence=%s",
                            pos.x, pos.y, pos.z, cursor.x, cursor.y, cursor.z, !failedItemCheck, packet.getSequence()
                    );
                    if (flagAndAlert(verbose) && shouldModifyPackets()) {
                        player.onPacketCancel();
                        event.setCancelled(true);
                    }
                }
            }
        }
    }

    static boolean isValidUsePosition(Vector3i position, ServerVersion packetVersion, ClientVersion clientVersion) {
        if (position.x != -1 || position.z != -1) return false;

        // PacketEvents reads the 1.7 Y sentinel as an unsigned byte.
        if (packetVersion.isOlderThanOrEquals(ServerVersion.V_1_7_10)) return position.y == 255;

        // PacketEvents has decoded the packed -1 as both signed -1 and unsigned 4095.
        return position.y == -1 || position.y == 4095
                || (position.y == 255 && clientVersion.isOlderThan(ClientVersion.V_1_8));
    }

    private boolean isEmpty(ItemStack itemStack) {
        return itemStack.getType() == null || itemStack.getType() == ItemTypes.AIR;
    }
}
