package cc.watchneko.checks.impl.aim;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.aim.AimTargetTraceUtil;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.math.MathUtil;
import com.github.retrooper.packetevents.protocol.player.GameMode;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@CheckData(
        name = "AimF",
        configName = "AimF",
        description = "Target-relative tracking lock, edge following, and exact geometric hits",
        decay = 0.05
)
public final class AimF extends Check implements RotationCheck {
    private static final int WINDOW_SAMPLES = 40;
    private static final long MAX_SAMPLE_GAP_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long EXACT_HIT_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(60);

    private volatile long mitigateDamageMs = 3000L;

    private PacketEntity lastTarget;
    private UUID world;
    private long lastTeleport;
    private SimpleCollisionBox lastLocations;
    private int movingTicksRemaining;

    private int lastErrorSide;
    private float lastAbsCenterError;
    private boolean hasPreviousError;
    private double edgeLockScore;

    private double followScore;

    private int windowCount;
    private double windowYawSum;
    private double windowErrorSum;
    private double windowMaxError;
    private long lastWindowSampleNanos;
    private double tightWindowBuffer;

    private final Deque<Long> exactHitTimes = new ArrayDeque<>(2);

    public AimF(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        mitigateDamageMs = Math.max(0L, config.getLongElse("AimF.mitigate-damage-ms", 3000L));
    }

    @Override
    public void process(RotationUpdate update) {
        if (!isDetectionEnabled()
                || player.gamemode != GameMode.SURVIVAL && player.gamemode != GameMode.ADVENTURE
                || player.inVehicle() || player.isFlying || player.isGliding
                || !player.actionManager.hasAttackedSince(1000L)) {
            resetTarget();
            return;
        }

        PacketEntity target = AimTargetTraceUtil.getPlayerTarget(player);
        UUID currentWorld = player.getWorldUID();
        if (target != lastTarget || currentWorld == null || !currentWorld.equals(world)
                || lastTeleport != player.lastServerTeleport) {
            resetTarget();
            lastTarget = target;
            world = currentWorld;
            lastTeleport = player.lastServerTeleport;
        }
        if (world == null || !AimTargetTraceUtil.canSample(player, update, target)
                || target.hasPendingMovement() || !player.isTickingReliablyFor(3)) {
            return;
        }

        SimpleCollisionBox locations = target.getPossibleLocationBoxes();
        if (lastLocations != null) {
            if (AimTargetTraceUtil.centerDistance(locations, lastLocations) >= 0.04) {
                movingTicksRemaining = 3;
            } else if (movingTicksRemaining > 0) {
                movingTicksRemaining--;
            }
        }
        lastLocations = locations.copy();

        double distance = AimTargetTraceUtil.horizontalCenterDistance(player, locations);
        if (!AimTargetTraceUtil.hasNarrowTarget(locations, distance)) {
            hasPreviousError = false;
            return;
        }

        boolean targetMoving = movingTicksRemaining > 0;
        if (!targetMoving) {
            hasPreviousError = false;
            return;
        }

        float toYaw = update.getTo().getYaw();
        float toPitch = update.getTo().getPitch();
        float deltaYaw = Math.abs(MathUtil.getAngleDifference(toYaw, update.getFrom().getYaw()));
        float deltaPitch = Math.abs(toPitch - update.getFrom().getPitch());
        float centerYaw = (float) AimTargetTraceUtil.directionToCenter(player, locations);
        float signedError = MathUtil.getAngleDifference(toYaw, centerYaw);
        float absError = Math.abs(signedError);
        if (!Float.isFinite(signedError) || !Float.isFinite(deltaYaw)) {
            resetTarget();
            return;
        }

        long now = System.nanoTime();
        checkEdgeLock(signedError, absError, deltaYaw);
        checkFollowTightness(absError, deltaYaw);
        checkTightWindow(absError, deltaYaw, now);
        checkExactGeometry(target, centerYaw, toYaw, toPitch, deltaYaw, deltaPitch, now);
    }

    private void checkEdgeLock(float signedError, float absError, float deltaYaw) {
        if (player.getDeltaXZ() < 0.05 || absError > 25.0f) {
            hasPreviousError = false;
            edgeLockScore = Math.max(0.0, edgeLockScore - 1.5);
            return;
        }

        int side = signedError >= 0.0f ? 1 : -1;
        if (!hasPreviousError || side != lastErrorSide) {
            edgeLockScore = 0.0;
        } else if (deltaYaw > 3.0f) {
            double errorChange = Math.abs(absError - lastAbsCenterError);
            double gain = GrimMath.clamp((1.0 - errorChange) * 3.5, -0.5, 3.5);
            edgeLockScore = GrimMath.clamp(edgeLockScore + gain, 0.0, 60.0);
            if (edgeLockScore > 28.0) {
                edgeLockScore -= 18.0;
                report(String.format(Locale.ROOT, "edge-lock err=%.2f dErr=%.2f dy=%.2f", absError, errorChange, deltaYaw));
            }
        }

        lastErrorSide = side;
        lastAbsCenterError = absError;
        hasPreviousError = true;
    }

    private void checkFollowTightness(float absError, float deltaYaw) {
        if (deltaYaw <= 3.0f) {
            return;
        }
        double delta = GrimMath.clamp((2.2 - absError) * Math.min(5.0, deltaYaw), -3.0, 2.0);
        followScore = Math.max(0.0, followScore + delta);
        if (followScore > 26.0) {
            followScore -= 10.0;
            report(String.format(Locale.ROOT, "follow err=%.2f dy=%.2f score=%.1f", absError, deltaYaw, followScore));
        }
    }

    private void checkTightWindow(float absError, float deltaYaw, long now) {
        if (windowCount > 0 && (now - lastWindowSampleNanos <= 0 || now - lastWindowSampleNanos > MAX_SAMPLE_GAP_NANOS)) {
            clearWindow();
        }
        lastWindowSampleNanos = now;
        windowYawSum += deltaYaw;
        windowErrorSum += absError;
        if (absError > windowMaxError) {
            windowMaxError = absError;
        }
        if (++windowCount < WINDOW_SAMPLES) {
            return;
        }

        double avgYaw = windowYawSum / windowCount;
        double avgError = windowErrorSum / windowCount;
        double maxError = windowMaxError;
        clearWindow();

        boolean lowMaxRatio = avgYaw >= 3.5 && maxError < 24.0 && (maxError / avgYaw) < 1.8;
        boolean tightAverage = avgYaw >= 3.5 && maxError <= 12.0 && avgError > 0.0 && (avgYaw / avgError) > 1.15;
        if (lowMaxRatio || tightAverage) {
            if (++tightWindowBuffer >= 2.0) {
                tightWindowBuffer = 0.5;
                report(String.format(Locale.ROOT, "tight-track avgDy=%.2f maxErr=%.2f avgErr=%.2f", avgYaw, maxError, avgError));
            }
        } else {
            tightWindowBuffer = Math.max(0.0, tightWindowBuffer - 0.5);
        }
    }

    private void checkExactGeometry(PacketEntity target, float centerYaw, float toYaw, float toPitch,
                                    float deltaYaw, float deltaPitch, long now) {
        SimpleCollisionBox hitbox = AimTargetTraceUtil.getTargetBox(target);
        String hitType = null;
        if (deltaYaw > 1.0f) {
            boolean exactCenterYaw = Math.abs(MathUtil.getAngleDifference(centerYaw, toYaw)) == 0.0f
                    && !AimTargetTraceUtil.isCardinalAngle(centerYaw);
            double closestYaw = AimTargetTraceUtil.closestYawToBox(player, hitbox);
            boolean exactClosestYaw = Double.isFinite(closestYaw)
                    && Math.abs(MathUtil.getAngleDifference((float) closestYaw, toYaw)) == 0.0f
                    && !AimTargetTraceUtil.isCardinalAngle(closestYaw);
            if (exactCenterYaw) {
                hitType = "exact-center-yaw";
            } else if (exactClosestYaw) {
                hitType = "exact-closest-yaw";
            }
        }
        if (hitType == null && deltaPitch > 1.0f) {
            float centerPitch = AimTargetTraceUtil.commonRotations(
                    player.x, player.y + player.getEyeHeight(), player.z, hitbox).y();
            if (Math.abs(toPitch - centerPitch) == 0.0f && Math.abs(centerPitch) > 1.0E-4f) {
                hitType = "exact-pitch";
            }
        }
        if (hitType == null) {
            return;
        }

        while (!exactHitTimes.isEmpty() && now - exactHitTimes.peekFirst() > EXACT_HIT_WINDOW_NANOS) {
            exactHitTimes.removeFirst();
        }
        exactHitTimes.addLast(now);
        if (exactHitTimes.size() >= 2) {
            exactHitTimes.clear();
            report(hitType);
        }
    }

    private void report(String details) {
        if (flagAndAlert(details) && mitigateDamageMs > 0L) {
            player.mitigateDamage(mitigateDamageMs);
        }
    }

    private void clearWindow() {
        windowCount = 0;
        windowYawSum = 0.0;
        windowErrorSum = 0.0;
        windowMaxError = 0.0;
    }

    private void resetTarget() {
        lastTarget = null;
        lastLocations = null;
        movingTicksRemaining = 0;
        hasPreviousError = false;
        edgeLockScore = 0.0;
        followScore = 0.0;
        tightWindowBuffer = 0.0;
        clearWindow();
    }
}
