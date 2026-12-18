package cc.watchneko.checks.impl.aim;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.aim.AimTargetTraceUtil;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.MathUtil;

@CheckData(name = "AimQ", description = "offset target rotation matching")
public final class AimQ extends Check implements RotationCheck {
    private final AimAlignment pitch = new AimAlignment(150, 110, 2);
    private final AimAlignment fallbackYaw = new AimAlignment(150, 110, 1.5f);
    private PacketEntity lastTarget;
    private long lastTeleport;

    public AimQ(PlayerData player) {
        super(player);
    }

    @Override
    public void process(RotationUpdate update) {
        PacketEntity target = AimTargetTraceUtil.getPlayerTarget(player);
        if (target != lastTarget || lastTeleport != player.lastServerTeleport || !player.actionManager.hasAttackedSince(2000L)) {
            lastTarget = target;
            lastTeleport = player.lastServerTeleport;
            pitch.clear();
            fallbackYaw.clear();
        }
        if (!isDetectionEnabled() || !player.actionManager.hasAttackedSince(50L) || player.getDeltaXZ() <= 0.1
                || !AimTargetTraceUtil.canSample(player, update, target)) return;

        var box = AimTargetTraceUtil.getTargetBox(target);
        var common = player.checkManager.getRotationCheck(AimA.class);
        if (common.isEnabled() && !common.isExemptPermission()) {
            fallbackYaw.clear();
        } else if (update.getDeltaXRotABS() > 0) {
            float centerYaw = (float) AimTargetTraceUtil.directionToCenter(player, box);
            report("yaw", fallbackYaw.add(Math.abs(MathUtil.getAngleDifference(centerYaw, update.getTo().getYaw()))));
        }
        if (update.getDeltaYRotABS() > 0) {
            float offset = AimTargetTraceUtil.offsetPitch(player.x, player.y + player.getEyeHeight(), player.z, box);
            report("pitch", pitch.add(Math.abs(offset - update.getTo().getPitch())));
        }
    }

    private void report(String axis, AimAlignment.Match match) {
        if (match != null && flagAndAlert("offset " + axis + " alignment avg=" + match.average() + " samples=" + match.close())) {
            player.mitigateDamage();
        }
    }
}
