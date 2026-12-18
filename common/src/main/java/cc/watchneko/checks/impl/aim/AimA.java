package cc.watchneko.checks.impl.aim;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.aim.AimTargetTraceUtil;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.MathUtil;

@CheckData(name = "AimA", description = "common target box alignment")
public final class AimA extends Check implements RotationCheck {
    private final AimAlignment pitch = new AimAlignment(150, 110, 2);
    private final AimAlignment feet = new AimAlignment(150, 110, 2);
    private final AimAlignment yaw = new AimAlignment(150, 110, 2);
    private PacketEntity lastTarget;
    private long lastTeleport;

    public AimA(PlayerData player) {
        super(player);
    }

    @Override
    public void process(RotationUpdate update) {
        PacketEntity target = AimTargetTraceUtil.getPlayerTarget(player);
        if (target != lastTarget || lastTeleport != player.lastServerTeleport || !player.actionManager.hasAttackedSince(2000L)) {
            lastTarget = target;
            lastTeleport = player.lastServerTeleport;
            pitch.clear();
            feet.clear();
            yaw.clear();
        }
        if (!isDetectionEnabled() || !player.actionManager.hasAttackedSince(50L) || player.getDeltaXZ() <= 0.1
                || !AimTargetTraceUtil.canSample(player, update, target)) return;

        var box = AimTargetTraceUtil.getTargetBox(target);
        double eyeY = player.y + player.getEyeHeight();
        var rotation = AimTargetTraceUtil.commonRotations(player.x, eyeY, player.z, box);
        if (update.getDeltaXRotABS() > 0) {
            report("yaw", yaw.add(Math.abs(MathUtil.getAngleDifference(rotation.x(), update.getTo().getYaw()))));
        }
        if (update.getDeltaYRotABS() > 0) {
            var center = pitch.add(Math.abs(rotation.y() - update.getTo().getPitch()));
            float feetPitch = AimTargetTraceUtil.feetPitch(player.x, eyeY, player.z, box);
            var lower = feet.add(Math.abs(feetPitch - update.getTo().getPitch()));
            report("pitch", lower != null && (center == null || lower.close() > center.close()) ? lower : center);
        }
    }

    private void report(String axis, AimAlignment.Match match) {
        if (match != null && flagAndAlert("common " + axis + " alignment avg=" + match.average() + " samples=" + match.close())) {
            player.mitigateDamage();
        }
    }
}
