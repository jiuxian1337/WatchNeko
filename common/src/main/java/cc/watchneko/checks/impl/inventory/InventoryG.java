package cc.watchneko.checks.impl.inventory;

import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.InventoryCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerInput;

@CheckData(name = "InventoryG", setback = 3, description = "Sent a entity action packet while inventory is open", experimental = true)
public class InventoryG extends InventoryCheck {
    private boolean lastInputShift;

    public InventoryG(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (player.packetStateData.lastPacketWasTeleport) return;
        super.onPacketReceive(event);
        if (event.isCancelled()) return;

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_INPUT
                && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_6)) {
            boolean shift = new WrapperPlayClientPlayerInput(event).isShift();
            boolean startedSneak = shift && !lastInputShift;
            lastInputShift = shift;
            if (!startedSneak) return;
            if (player.openWindow.mustBeOpen()) {
                if (flagAndAlert() && shouldSetback() && !player.noSetbackPermission && shouldModifyPackets()) {
                    closeInventory();
                }
            } else if (player.openWindow.mustBeClosed()) {
                reward();
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.ENTITY_ACTION) {
            WrapperPlayClientEntityAction wrapper = new WrapperPlayClientEntityAction(event);
            WrapperPlayClientEntityAction.Action action = wrapper.getAction();

            if (action == WrapperPlayClientEntityAction.Action.STOP_SNEAKING
                    || action == WrapperPlayClientEntityAction.Action.STOP_SPRINTING
                    || action == WrapperPlayClientEntityAction.Action.STOP_JUMPING_WITH_HORSE) {
                return;
            }

            if (player.openWindow.mustBeOpen()) {
                if (flagAndAlert() && shouldSetback() && !player.noSetbackPermission && shouldModifyPackets()) {
                    closeInventory();
                }
            } else if (player.openWindow.mustBeClosed()) {
                reward();
            }
        }
    }
}
