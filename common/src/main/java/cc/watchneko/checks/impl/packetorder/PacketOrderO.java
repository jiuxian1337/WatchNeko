package cc.watchneko.checks.impl.packetorder;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;

import static com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying.isFlying;

@CheckData(name = "PacketOrderO", experimental = true)
public class PacketOrderO extends Check implements PacketCheck {
    private boolean flying;

    public PacketOrderO(final PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        var type = event.getPacketType();
        if (type == PacketType.Play.Client.CLIENT_TICK_END || !player.supportsEndTick()
                || player.getClientVersion() != event.getServerVersion().toClientVersion()
                || player.packetStateData.lastPacketWasTeleport) {
            flying = false;
            return;
        }

        if (isFlying(type)) {
            flying = !event.isCancelled() && !player.packetStateData.lastPacketWasOnePointSeventeenDuplicate;
            return;
        }

        if (flying && !event.isCancelled() && isOrderedInput(type)) {
            if (player.inVehicle() && type == PacketType.Play.Client.ENTITY_ACTION) {
                WrapperPlayClientEntityAction.Action action = new WrapperPlayClientEntityAction(event).getAction();
                if (action == WrapperPlayClientEntityAction.Action.START_SPRINTING || action == WrapperPlayClientEntityAction.Action.STOP_SPRINTING) {
                    return;
                }
            }

            flagAndAlert("type=" + type);
        }
    }

    static boolean isOrderedInput(PacketTypeCommon type) {
        // Network replies, screen input, and UI actions can be emitted independently of the world tick.
        return type == PacketType.Play.Client.ATTACK || type == PacketType.Play.Client.INTERACT_ENTITY
                || type == PacketType.Play.Client.PLAYER_DIGGING || type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || type == PacketType.Play.Client.USE_ITEM || type == PacketType.Play.Client.ENTITY_ACTION
                || CombatPackets.isSwing(type) || PacketOrderProcessor.isPickItem(type);
    }
}
