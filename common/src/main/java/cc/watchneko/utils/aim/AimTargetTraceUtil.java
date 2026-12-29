package cc.watchneko.utils.aim;

import cc.watchneko.analysis.aim.AimHeuristicGate;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.math.MathUtil;
import cc.watchneko.utils.math.Vec2f;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.ReachUtils;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;

public final class AimTargetTraceUtil {
    private static final double MAX_TARGET_SPREAD = Math.sin(Math.toRadians(1.5));

    private AimTargetTraceUtil() {
    }

    public static PacketEntity getPlayerTarget(PlayerData player) {
        PacketEntity target = player.getTarget();
        return target != null && target.canHit() ? target : null;
    }

    public static boolean canSample(PlayerData player, RotationUpdate update, PacketEntity target) {
        return target != null && target.type == EntityTypes.PLAYER && target.riding == null
                && !update.isCinematic() && !update.isCinematic2()
                && !AimHeuristicGate.dropRotation(player, update);
    }

    public static SimpleCollisionBox getTargetBox(PacketEntity target) {
        return target.getPossibleCollisionBoxes().copy();
    }

    public static double centerX(SimpleCollisionBox box) {
        return (box.minX + box.maxX) * 0.5;
    }

    public static double centerY(SimpleCollisionBox box) {
        return (box.minY + box.maxY) * 0.5;
    }

    public static double centerZ(SimpleCollisionBox box) {
        return (box.minZ + box.maxZ) * 0.5;
    }

    public static double horizontalCenterDistance(PlayerData player, SimpleCollisionBox box) {
        double dx = centerX(box) - player.x;
        double dz = centerZ(box) - player.z;
        return Math.hypot(dx, dz);
    }

    public static double centerDistance(SimpleCollisionBox first, SimpleCollisionBox second) {
        double dx = centerX(first) - centerX(second);
        double dy = centerY(first) - centerY(second);
        double dz = centerZ(first) - centerZ(second);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    public static double directionToCenter(PlayerData player, SimpleCollisionBox box) {
        double x = centerX(box);
        double z = centerZ(box);
        return Math.toDegrees(Math.atan2(z - player.z, x - player.x)) - 90.0;
    }

    public static float angleToCenter(PlayerData player, float yaw, SimpleCollisionBox box) {
        return Math.abs(MathUtil.getAngleDifference(yaw, (float) directionToCenter(player, box)));
    }

    public static boolean hasNarrowTarget(SimpleCollisionBox locations, double distance) {
        double radius = Math.hypot(locations.maxX - locations.minX, locations.maxZ - locations.minZ) * 0.5;
        return distance >= 1.0 && distance <= 6.0 && radius <= distance * MAX_TARGET_SPREAD;
    }

    public static double closestYawToBox(PlayerData player, SimpleCollisionBox box) {
        double cx = GrimMath.clamp(player.x, box.minX, box.maxX);
        double cz = GrimMath.clamp(player.z, box.minZ, box.maxZ);
        double dx = cx - player.x;
        double dz = cz - player.z;
        if (dx == 0.0 && dz == 0.0) {
            return Double.NaN;
        }
        return Math.toDegrees(Math.atan2(dz, dx)) - 90.0;
    }

    public static boolean isCardinalAngle(double degrees) {
        double mod = ((degrees % 90.0) + 90.0) % 90.0;
        return mod < 1.0E-4 || 90.0 - mod < 1.0E-4;
    }

    public static boolean rayHitsBox(PlayerData player, double originX, double eyeY, double originZ,
                                     float yaw, float pitch, SimpleCollisionBox box, double maxRange, double expand) {
        SimpleCollisionBox targetBox = box.copy().expand(expand);
        Vector3dm origin = new Vector3dm(originX, eyeY, originZ);
        if (ReachUtils.isVecInside(targetBox, origin)) {
            return true;
        }
        Vector3dm look = ReachUtils.getLook(player, yaw, pitch);
        Vector3dm end = new Vector3dm(
                originX + look.getX() * maxRange,
                eyeY + look.getY() * maxRange,
                originZ + look.getZ() * maxRange);
        return ReachUtils.calculateIntercept(targetBox, origin, end).first() != null;
    }

    public static Vec2f genericRotations(PlayerData player, double x, double y, double z, SimpleCollisionBox box) {
        double diffX = centerX(box) + 0.1 - x;
        double diffY = box.minY - 2.2 + player.getEyeHeight() - y;
        double diffZ = centerZ(box) + 0.1 - z;
        double dist = Math.sqrt(diffX * diffX + diffZ * diffZ);
        float yaw = (float) (Math.atan2(diffZ, diffX) * 180.0 / Math.PI) - 90.0F;
        float pitch = (float) (-(Math.atan2(diffY, dist) * 180.0 / Math.PI));
        double pitchToEntity = -Math.toDegrees(Math.atan(diffY / dist));
        pitch += -MathUtil.wrapAngleTo180_float(pitch - (float) pitchToEntity) - 2.5F;
        return new Vec2f(yaw, pitch);
    }

    public static Vec2f commonRotations(double x, double eyeY, double z, SimpleCollisionBox box) {
        return relativeDirection(centerX(box) - x, centerY(box) - eyeY, centerZ(box) - z);
    }

    public static Vec2f predictiveRotations(double x, double eyeY, double z, SimpleCollisionBox current,
                                            SimpleCollisionBox previous, long elapsedTicks) {
        double dx = centerX(current) - x + (centerX(current) - centerX(previous)) / elapsedTicks;
        double dy = centerY(current) - eyeY + (centerY(current) - centerY(previous)) / elapsedTicks;
        double dz = centerZ(current) - z + (centerZ(current) - centerZ(previous)) / elapsedTicks;
        return relativeDirection(dx, dy, dz);
    }

    public static float offsetPitch(double x, double eyeY, double z, SimpleCollisionBox box) {
        double targetY = box.minY + (box.maxY - box.minY) * 0.81;
        return (float) -Math.toDegrees(Math.atan2(targetY - eyeY, Math.hypot(centerX(box) - x, centerZ(box) - z))) + 4;
    }

    public static float feetPitch(double x, double eyeY, double z, SimpleCollisionBox box) {
        return (float) -Math.toDegrees(Math.atan2(box.minY - eyeY, Math.hypot(centerX(box) - x, centerZ(box) - z)));
    }

    private static Vec2f relativeDirection(double dx, double dy, double dz) {
        float yaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90;
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
        return new Vec2f(yaw, pitch);
    }
}
