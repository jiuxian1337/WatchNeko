package cc.watchneko.analysis;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.GetBoundingBox;
import cc.watchneko.utils.nmsutil.ReachUtils;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;

/** Attack-time view alignment and the spread of the compensated target's possible positions. */
public record AttackTargetGeometry(double lookDot, double distance, double positionRadius, AngularAxes axes) {
    private static final double FULL_TURN = 2.0 * Math.PI;
    private static final double VERTICAL_LOOK = 1.0e-6;

    public record AngularAxis(double errorDegrees, double marginDegrees, double spanDegrees) {}
    public record AngularAxes(AngularAxis yaw, AngularAxis pitch) {}

    public AttackTargetGeometry(double lookDot, double distance, double positionRadius) {
        this(lookDot, distance, positionRadius, null);
    }

    public static AttackTargetGeometry capture(PlayerData player, int entityId) {
        if (entityId == player.entityID || player.inVehicle() || player.packetStateData.lastPacketWasTeleport) {
            return null;
        }
        final var target = player.compensatedEntities.getEntity(entityId);
        if (target == null || target.type != EntityTypes.PLAYER || target.riding != null || target.isDead
                || !target.canHit() || target.hasPendingMovement()) {
            return null;
        }
        final var look = ReachUtils.getLook(player, player.getYaw(), player.getPitch());
        final double halfHeight = GetBoundingBox.getEntityDimensions(player, target)[1] * 0.5;
        return project(look, target.getPossibleLocationBoxes(), target.getPossibleCollisionBoxes(),
                player.x, player.y + player.getEyeHeight(), player.z, halfHeight);
    }

    static AttackTargetGeometry project(Vector3dm look, SimpleCollisionBox feet, SimpleCollisionBox hitbox,
                                        double eyeX, double eyeY, double eyeZ, double halfHeight) {
        final double dx = (feet.minX + feet.maxX) * 0.5 - eyeX;
        final double dy = (feet.minY + feet.maxY) * 0.5 + halfHeight - eyeY;
        final double dz = (feet.minZ + feet.maxZ) * 0.5 - eyeZ;
        final double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        final double lookLength = look.length();
        final double extentX = feet.maxX - feet.minX;
        final double extentY = feet.maxY - feet.minY;
        final double extentZ = feet.maxZ - feet.minZ;
        final double radius = 0.5 * Math.sqrt(extentX * extentX + extentY * extentY + extentZ * extentZ);
        if (!Double.isFinite(distance) || distance <= 0.0 || !Double.isFinite(lookLength) || lookLength <= 0.0
                || !Double.isFinite(radius)) {
            return null;
        }
        final double dot = look.getX() / lookLength * (dx / distance)
                + look.getY() / lookLength * (dy / distance)
                + look.getZ() / lookLength * (dz / distance);
        final var axes = angularAxes(look, lookLength, hitbox, eyeX, eyeY, eyeZ, dx, dy, dz);
        return new AttackTargetGeometry(Math.max(-1.0, Math.min(1.0, dot)), distance, radius, axes);
    }

    private static AngularAxes angularAxes(Vector3dm look, double lookLength, SimpleCollisionBox hitbox,
                                           double eyeX, double eyeY, double eyeZ, double dx, double dy, double dz) {
        final double minX = hitbox.minX - eyeX;
        final double minY = hitbox.minY - eyeY;
        final double minZ = hitbox.minZ - eyeZ;
        final double maxX = hitbox.maxX - eyeX;
        final double maxY = hitbox.maxY - eyeY;
        final double maxZ = hitbox.maxZ - eyeZ;
        if (!Double.isFinite(minX + minY + minZ + maxX + maxY + maxZ)
                || minX > maxX || minY > maxY || minZ > maxZ) {
            return null;
        }
        final double near = Math.hypot(intervalMargin(0.0, minX, maxX), intervalMargin(0.0, minZ, maxZ));
        final double far = Math.hypot(Math.max(Math.abs(minX), Math.abs(maxX)),
                Math.max(Math.abs(minZ), Math.abs(maxZ)));
        final double viewHorizontal = Math.hypot(look.getX(), look.getZ());
        final double centerHorizontal = Math.hypot(dx, dz);
        final double viewPitch = Math.atan2(look.getY(), viewHorizontal);
        final double pitchMin = Math.atan2(minY, minY < 0.0 ? near : far);
        final double pitchMax = Math.atan2(maxY, maxY > 0.0 ? near : far);
        final var pitch = degrees(Math.atan2(dy, centerHorizontal) - viewPitch,
                intervalMargin(viewPitch, pitchMin, pitchMax), pitchMax - pitchMin);
        final var yaw = viewHorizontal <= VERTICAL_LOOK * lookLength || centerHorizontal == 0.0 ? null
                : yawAxis(look, dx, dz, minX, minZ, maxX, maxZ, near == 0.0);
        return new AngularAxes(yaw, pitch);
    }

    private static AngularAxis yawAxis(Vector3dm look, double dx, double dz,
                                       double minX, double minZ, double maxX, double maxZ, boolean containsEye) {
        final double viewYaw = Math.atan2(look.getX(), look.getZ());
        final double error = wrap(Math.atan2(dx, dz) - viewYaw);
        if (containsEye) {
            return degrees(error, 0.0, FULL_TURN);
        }

        // The horizontal rectangle lies in a half-plane from the eye. Unwrap around its center.
        final double reference = Math.atan2((minX + maxX) * 0.5, (minZ + maxZ) * 0.5);
        final double minXMinZ = wrap(Math.atan2(minX, minZ) - reference);
        final double minXMaxZ = wrap(Math.atan2(minX, maxZ) - reference);
        final double maxXMinZ = wrap(Math.atan2(maxX, minZ) - reference);
        final double maxXMaxZ = wrap(Math.atan2(maxX, maxZ) - reference);
        final double lower = Math.min(Math.min(minXMinZ, minXMaxZ), Math.min(maxXMinZ, maxXMaxZ));
        final double upper = Math.max(Math.max(minXMinZ, minXMaxZ), Math.max(maxXMinZ, maxXMaxZ));
        final double relativeView = wrap(viewYaw - reference);
        final double margin = Math.min(intervalMargin(relativeView, lower, upper), Math.min(
                intervalMargin(relativeView + FULL_TURN, lower, upper),
                intervalMargin(relativeView - FULL_TURN, lower, upper)));
        return degrees(error, margin, upper - lower);
    }

    private static double intervalMargin(double value, double lower, double upper) {
        return Math.max(0.0, Math.max(lower - value, value - upper));
    }

    private static double wrap(double angle) {
        return Math.IEEEremainder(angle, FULL_TURN);
    }

    private static AngularAxis degrees(double error, double margin, double span) {
        return new AngularAxis(Math.toDegrees(error), Math.toDegrees(margin), Math.toDegrees(span));
    }
}
