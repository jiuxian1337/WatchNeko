package cc.watchneko.checks.impl.badpackets;

import cc.watchneko.analysis.aim.AimHeuristicGate;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.math.MathUtil;

@CheckData(
        name = "BadPacketsZ",
        configName = "BadPacketsZ",
        description = "out-of-range pitch or repeated sub-step pitch",
        decay = 0.05
)
public final class BadPacketsZ extends Check implements RotationCheck {

    private static final int BUFFER_LIMIT = 70;
    private static final int ADD_BUFFER = 20;

    private int buffer;

    public BadPacketsZ(final PlayerData player) {
        super(player);
    }

    @Override
    public void process(final RotationUpdate update) {
        if (!isDetectionEnabled() || AimHeuristicGate.dropRotation(player, update)
                || update.isCinematic() || update.isCinematic2() || update.getProcessor() == null) {
            buffer = 0;
            return;
        }

        final float yaw = Math.abs(MathUtil.getAngleDifference(update.getTo().getYaw(), update.getFrom().getYaw()));
        final float from = update.getFrom().getPitch();
        final float to = update.getTo().getPitch();
        final double step = update.getProcessor().getModeY();
        if (yaw > 0.5f && isSubStep(from, to, step)) {
            buffer += ADD_BUFFER;
            if (buffer > BUFFER_LIMIT) {
                flagAndAlert("pitch step=" + Math.abs(to - from) + " mouse step=" + step);
                buffer = 0;
            }
        } else {
            buffer = Math.max(0, buffer - 1);
        }
    }

    boolean handlesInvalidPitch() {
        return isDetectionEnabled();
    }

    static boolean isSubStep(float from, float to, double step) {
        if (!(step >= MathUtil.MINIMUM_DIVISOR && step <= 0.615) || Math.abs(from) >= 90 || Math.abs(to) >= 90) return false;
        final double delta = Math.abs((double) to - from);
        final double rounding = 2 * Math.max(Math.ulp(from), Math.ulp(to));
        return delta > rounding && delta < Math.min(0.001, step * 0.25);
    }
}
