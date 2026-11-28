package cc.watchneko.checks.impl.aim;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.aim.AimTargetTraceUtil;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.MathUtil;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.GameMode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@CheckData(
        name = "AimJ",
        description = "stable optimal-yaw deviation",
        experimental = true,
        requiresExactPunishmentMatch = true
)
public final class AimJ extends Check implements RotationCheck {
    private static final int WINDOW_SIZE = 25;
    private final List<Double> differenceSamples = new ArrayList<>(WINDOW_SIZE);
    private final List<Float> yawSamples = new ArrayList<>(WINDOW_SIZE);
    private PacketEntity lastTarget;
    private UUID world;
    private long lastTeleport;

    public AimJ(PlayerData player) {
        super(player);
    }

    @Override
    public void process(RotationUpdate update) {
        if (!isDetectionEnabled()
                || player.gamemode != GameMode.SURVIVAL && player.gamemode != GameMode.ADVENTURE
                || player.inVehicle() || player.isGliding || player.isFlying
                || player.packetStateData.lastPacketWasTeleport || player.packetStateData.horseInteractCausedForcedRotation
                || !player.actionManager.hasAttackedSince(1400L)) {
            resetEvidence();
            lastTarget = null;
            return;
        }

        PacketEntity target = AimTargetTraceUtil.getPlayerTarget(player);
        UUID currentWorld = player.getWorldUID();
        if (target != lastTarget || currentWorld == null || !currentWorld.equals(world)
                || lastTeleport != player.lastServerTeleport) {
            resetEvidence();
            lastTarget = target;
            world = currentWorld;
            lastTeleport = player.lastServerTeleport;
        }
        if (!player.actionManager.hasAttackedSince(300L) || currentWorld == null
                || target == null || target.type != EntityTypes.PLAYER || target.riding != null
                || target.hasPendingMovement() || player.packetStateData.lastPacketWasOnePointSeventeenDuplicate
                || update.isCinematic() || update.isCinematic2() || !player.isTickingReliablyFor(3)) return;

        float deltaYaw = yawMagnitude(update);
        if (!(deltaYaw > 3f)) return;
        SimpleCollisionBox locations = target.getPossibleLocationBoxes();
        if (!AimX.hasNarrowTarget(locations, AimTargetTraceUtil.horizontalCenterDistance(player, locations))) return;
        float optimalYaw = (float) AimTargetTraceUtil.directionToCenter(player, locations);
        double difference = Math.abs(MathUtil.getAngleDifference(update.getTo().getYaw(), optimalYaw));
        if (!Double.isFinite(difference)) return;
        differenceSamples.add(difference);
        yawSamples.add(deltaYaw);
        if (differenceSamples.size() < WINDOW_SIZE) return;

        double average = MathUtil.getAverageDouble(differenceSamples);
        double deviation = MathUtil.getStandardDeviation(differenceSamples);
        double averageYaw = MathUtil.getAverage(yawSamples);
        differenceSamples.clear();
        yawSamples.clear();

        if (average > 0.2 && average < 3.5 && deviation < 2.4 && averageYaw > 6.0) {
            if (++buffer > 8 && flagAndAlert(String.format(Locale.ROOT, "dev=%.2f, avg=%.2f, yaw=%.2f, buf=%.2f",
                    deviation, average, averageYaw, buffer))) {
                buffer = 0;
            }
        } else {
            buffer = Math.max(0.0, buffer - 1.25);
        }
    }

    static float yawMagnitude(RotationUpdate update) {
        return Math.abs(MathUtil.getAngleDifference(update.getTo().getYaw(), update.getFrom().getYaw()));
    }

    private void resetEvidence() {
        differenceSamples.clear();
        yawSamples.clear();
        buffer = 0;
    }
}
