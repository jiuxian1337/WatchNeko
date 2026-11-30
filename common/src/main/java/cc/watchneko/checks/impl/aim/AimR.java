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

@CheckData(name = "AimR", description = "predictive target tracking")
public final class AimR extends Check implements RotationCheck {
    private final AimAlignment pitch = new AimAlignment(100, 75, 1);
    private final AimAlignment yaw = new AimAlignment(100, 75, 1.5f);
    private PacketEntity lastTarget;
    private SimpleCollisionBox lastTargetBox;
    private long lastTargetTick;
    private long lastTeleport;

    public AimR(PlayerData player) {
        super(player);
    }

    @Override
    public void process(RotationUpdate update) {
        PacketEntity target = AimTargetTraceUtil.getPlayerTarget(player);
        if (!isDetectionEnabled() || !player.actionManager.hasAttackedSince(2000L)) {
            resetTarget();
            return;
        }
        if (lastTarget != target || lastTeleport != player.lastServerTeleport) resetTarget();
        if (!AimTargetTraceUtil.canSample(player, update, target)) {
            lastTargetBox = null;
            return;
        }

        var current = AimTargetTraceUtil.getTargetBox(target);
        long tick = update.getTick();
        long elapsed = tick - lastTargetTick;
        if (lastTargetBox != null && elapsed <= 0) return;
        if (lastTargetBox != null && elapsed <= 4 && player.actionManager.hasAttackedSince(50L) && player.getDeltaXZ() > 0.1
                && AimTargetTraceUtil.centerDistance(current, lastTargetBox) >= 0.03125D) {
            var rotation = AimTargetTraceUtil.predictiveRotations(
                    player.x, player.y + player.getEyeHeight(), player.z, current, lastTargetBox, elapsed);
            if (update.getDeltaXRotABS() > 0) {
                report("yaw", yaw.add(Math.abs(MathUtil.getAngleDifference(rotation.x(), update.getTo().getYaw()))));
            }
            if (update.getDeltaYRotABS() > 0) {
                report("pitch", pitch.add(Math.abs(rotation.y() - update.getTo().getPitch())));
            }
        }
        lastTarget = target;
        lastTeleport = player.lastServerTeleport;
        lastTargetBox = current;
        lastTargetTick = tick;
    }

    private void report(String axis, AimAlignment.Match match) {
        if (match != null && flagAndAlert("predicted " + axis + " alignment avg=" + match.average() + " samples=" + match.close())) {
            player.mitigateDamage();
        }
    }

    private void resetTarget() {
        lastTarget = null;
        lastTargetBox = null;
        pitch.clear();
        yaw.clear();
    }
}
