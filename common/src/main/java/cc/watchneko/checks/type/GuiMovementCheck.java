package cc.watchneko.checks.type;

import cc.watchneko.checks.Check;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;

public abstract class GuiMovementCheck extends Check implements PacketCheck {
    private boolean movingAtPreviousTickEnd;
    private int confirmationTicks;
    private long teleport;

    protected GuiMovementCheck(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || !player.supportsEndTick()) {
            reset();
            return;
        }
        if (teleport != player.lastServerTeleport || player.packetStateData.lastPacketWasTeleport
                || player.serverOpenedInventoryThisTick || player.gamemode == GameMode.SPECTATOR || player.inVehicle()) {
            teleport = player.lastServerTeleport;
            reset();
            return;
        }
        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END) {
            if (event.isCancelled()) {
                reset();
                return;
            }
            movingAtPreviousTickEnd = player.packetStateData.knownInput.hasHorizontalInput();
            if (!movingAtPreviousTickEnd) {
                confirmationTicks = 0;
            } else if (confirmationTicks > 0 && --confirmationTicks == 0) {
                flagAndAlert("horizontal input persisted across GUI action");
            }
        }
    }

    protected final void observeGuiAction(PacketReceiveEvent event) {
        if (!event.isCancelled() && movingAtPreviousTickEnd
                && player.packetStateData.knownInput.hasHorizontalInput() && confirmationTicks == 0) {
            // Opening or closing a screen can leave the previous input visible until the next full tick.
            confirmationTicks = 2;
        }
    }

    private void reset() {
        movingAtPreviousTickEnd = false;
        confirmationTicks = 0;
    }
}
