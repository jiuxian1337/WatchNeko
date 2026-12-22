package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.math.MathUtil;
import com.github.retrooper.packetevents.protocol.world.BlockFace;

@CheckData(
        name = "ScaffoldC",
        configName = "ScaffoldC",
        decay = 0.86,
        description = ""
)
public final class ScaffoldC extends ScaffoldCheck {

    private float dYaw;
    private float dPitch;
    private long lastRotationTick;
    private long lastPlaceTick;
    private long lastTeleport;
    private boolean hasPlacement;
    private boolean turnAfterPlacement;

    public ScaffoldC(PlayerData player) {
        super(player);
    }

    @Override
    public void process(RotationUpdate rotationUpdate) {
        if (!isDetectionEnabled() || player.packetStateData.lastPacketWasTeleport
                || player.packetStateData.horseInteractCausedForcedRotation || player.vehicleData.wasVehicleSwitch
                || player.packetStateData.lastPacketWasOnePointSeventeenDuplicate || lastTeleport != player.lastServerTeleport) {
            lastTeleport = player.lastServerTeleport;
            hasPlacement = false;
            turnAfterPlacement = false;
            dYaw = dPitch = 0;
            buffer = 0;
            return;
        }
        dYaw = Math.abs(MathUtil.getAngleDifference(rotationUpdate.getTo().getYaw(), rotationUpdate.getFrom().getYaw()));
        dPitch = rotationUpdate.getDeltaYRotABS();
        lastRotationTick = rotationUpdate.getTick();
        if (hasPlacement && lastRotationTick - lastPlaceTick <= 3 && (dYaw > 127 || dPitch > 127)) {
            turnAfterPlacement = true;
        }
    }

    @Override
    public void onBlockPlace(final BlockPlace place) {
        if (!isDetectionEnabled() || place.isCancelled() || !place.isBlock || !place.hasPlacementPosition()
                || place.replaceClicked || place.position.y >= player.y) {
            return;
        }
        final BlockFace face = place.getFace();
        if (face == BlockFace.UP || face == BlockFace.DOWN) return;


        final int tick = WatchNekoAPI.INSTANCE.getTickManager().currentTick;
        final boolean continuous = continuesBridge(place, tick);
        if (!continuous) buffer = 0;
        final boolean freshTurn = lastTeleport == player.lastServerTeleport && tick - lastRotationTick <= 2
                && (dYaw > 36 || dPitch > 36);
        final boolean turnaround = continuous && turnAfterPlacement && tick - lastPlaceTick <= 6;
        if (turnaround) {
            buffer += 2;
        } else if (freshTurn && !player.isSneaking) {
            buffer++;
        } else {
            buffer = Math.max(0, buffer - 0.5F);
        }

        if (buffer >= 2) {
            if (flagAndAlert("dy=" + dYaw + "\ndp=" + dPitch + "\nturnaround=" + turnaround)) {
                if (shouldCancel()) {
                    cancel();
                    player.mitigateDamage();
                    place.resync();
                }
                buffer = 1;
            }
        }
        turnAfterPlacement = false;
        hasPlacement = true;
        lastPlaceTick = tick;
    }
}
