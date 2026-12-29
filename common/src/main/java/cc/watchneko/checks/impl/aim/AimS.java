package cc.watchneko.checks.impl.aim;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.aim.AimTargetTraceUtil;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.MathUtil;

import java.util.ArrayDeque;
import java.util.Collection;

@CheckData(name = "AimS", configName = "AimS", decay = 0.845)
public final class AimS extends Check implements RotationCheck {
    private final ArrayDeque<TrackingSample> window = new ArrayDeque<>();
    private int maxBuffer;
    private double minDeltaX;
    private double maxDeltaY;
    private double ratioThreshold;
    private int windowSize;
    private PacketEntity lastTarget;
    private double lastBearing;
    private long lastTick;

    public AimS(PlayerData player) {
        super(player);
        lastTick = -1;
    }

    @Override
    public void process(final RotationUpdate update) {
        long currentTick = update.getTick();
        if (currentTick == lastTick) return;

        PacketEntity target = AimTargetTraceUtil.getPlayerTarget(player);
        if (!isDetectionEnabled() || !player.actionManager.hasAttackedSince(300L)
                || Math.abs(update.getTo().getPitch()) >= 90 || !AimTargetTraceUtil.canSample(player, update, target)) {
            lastTarget = null;
            lastTick = currentTick;
            window.clear();
            rewardBufferAndVL();
            return;
        }

        var locations = target.getPossibleLocationBoxes();
        double distance = AimTargetTraceUtil.horizontalCenterDistance(player, locations);
        double bearing = AimTargetTraceUtil.directionToCenter(player, locations);
        boolean continuous = lastTarget == target && currentTick - lastTick <= 3;
        double targetTurn = MathUtil.getAngleDifference((float) bearing, (float) lastBearing);
        lastBearing = bearing;
        lastTarget = target;
        lastTick = currentTick;

        float yawTurn = MathUtil.getAngleDifference(update.getTo().getYaw(), update.getFrom().getYaw());
        float pitchTurn = update.getDeltaYRotABS();
        double error = Math.abs(MathUtil.getAngleDifference(update.getTo().getYaw(), (float) bearing));
        if (!continuous || !AimTargetTraceUtil.hasNarrowTarget(locations, distance) || pitchTurn >= maxDeltaY
                || Math.abs(yawTurn) <= minDeltaX || error > 0.2 || Math.abs(yawTurn - targetTurn) > 0.3) {
            window.clear();
            buffer = Math.max(buffer - 0.5, 0);
            return;
        }

        window.addLast(new TrackingSample(Math.abs(yawTurn) / (pitchTurn + 0.0001), targetTurn, error));
        if (window.size() > windowSize) window.removeFirst();
        if (window.size() == windowSize && locked(window, ratioThreshold) && ++buffer > maxBuffer
                && flagAndAlert("horizontal lock yaw=" + yawTurn + " target turn=" + targetTurn + " error=" + error)) {
            buffer = 0;
            if (getViolations() > 5) player.mitigateDamage();
        }
    }

    static boolean locked(Collection<TrackingSample> samples, double ratioThreshold) {
        double minTurn = Double.POSITIVE_INFINITY;
        double maxTurn = Double.NEGATIVE_INFINITY;
        double error = 0;
        double ratio = 0;
        for (TrackingSample sample : samples) {
            minTurn = Math.min(minTurn, sample.targetTurn());
            maxTurn = Math.max(maxTurn, sample.targetTurn());
            ratio += sample.ratio();
            error += sample.error();
        }
        return ratio > samples.size() * ratioThreshold
                && (maxTurn - minTurn > 0.75 || error <= 0.02 * samples.size());
    }

    record TrackingSample(double ratio, double targetTurn, double error) {}

    @Override
    public void onReload(ConfigManager config) {
        maxBuffer = config.getIntElse(getConfigName() + ".buffer", 7);
        minDeltaX = config.getDoubleElse(getConfigName() + ".min-deltaX", 1.0D);
        maxDeltaY = config.getDoubleElse(getConfigName() + ".max-deltaY", 0.0001D);
        ratioThreshold = config.getDoubleElse(getConfigName() + ".ratio-threshold", 1000.0D);
        windowSize = Math.max(2, config.getIntElse(getConfigName() + ".window-size", 5));
        if (window != null) window.clear();
    }
}
