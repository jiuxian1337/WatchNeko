package cc.watchneko.predictionengine;

import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementEntityCollisions.Collider;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.VectorData;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.Collisions;
import cc.watchneko.utils.nmsutil.GetBoundingBox;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import it.unimi.dsi.fastutil.floats.FloatArraySet;
import it.unimi.dsi.fastutil.floats.FloatArrays;

import java.util.ArrayList;
import java.util.List;

/** Clips one physics candidate against block shapes and the feasible hard entity positions. */
public final class MovementCollisionSolver {
    private static final double PUSH_QUERY_MARGIN = 1.0;

    private MovementCollisionSolver() {}

    public static Vector3dm solve(PlayerData player, double x, double y, double z, double previousY, VectorData candidate) {
        if (candidate != null) player.uncertaintyHandler.isStepMovement = false;
        Result result = calculate(player, x, y, z, previousY, candidate, false);
        if (candidate != null) {
            player.uncertaintyHandler.isStepMovement = result.stepped();
            player.movementSimulation.candidateShove(result.shove());
        }
        return result.travel();
    }

    /** Safe setback projection requires agreement across the feasible positions of the colliders. */
    public static Result setbackMovement(PlayerData player, Vector3dm velocity) {
        return calculate(player, velocity.getX(), velocity.getY(), velocity.getZ(), velocity.getY(), null, true);
    }

    public enum GroundContact {
        SUPPORTED, UNSUPPORTED, UNKNOWN
    }

    public static GroundContact groundNearPosition(PlayerData player, double x, double y, double z) {
        double threshold = player.getMovementThreshold();
        var feet = GetBoundingBox.getBoundingBoxFromPosAndSize(player, x, y + threshold, z, 0.6F, 0.001F);
        feet.expand(threshold, 0, threshold);
        return groundBelow(player, feet, threshold * 2 + SimpleCollisionBox.COLLISION_EPSILON, y);
    }

    static GroundContact groundBelow(PlayerData player, SimpleCollisionBox feet, double distance, double actorFeet) {
        SimpleCollisionBox sweep = feet.copy().expandToCoordinate(0, -distance, 0);
        List<SimpleCollisionBox> blocks = collisionBlocks(player, feet, sweep, false);
        for (SimpleCollisionBox block : blocks) {
            if (block.collideY(feet, -distance) > -distance) return GroundContact.SUPPORTED;
        }
        var worlds = MovementEntityCollisions.worlds(player.movementSimulation.hardEntities(player), sweep, actorFeet, false);
        if (worlds == null) return GroundContact.UNKNOWN;
        for (List<Collider> world : worlds) {
            for (Collider entity : world) {
                if (entity.box().collideY(feet, -distance) > -distance) return GroundContact.SUPPORTED;
            }
        }
        return GroundContact.UNSUPPORTED;
    }

    public static boolean mayIntersectEntity(PlayerData player, SimpleCollisionBox region, double actorFeet) {
        var worlds = MovementEntityCollisions.worlds(player.movementSimulation.hardEntities(player), region, actorFeet, false);
        if (worlds == null) return true;
        for (List<Collider> world : worlds) {
            for (Collider entity : world) {
                if (entity.box().isIntersected(region)) return true;
            }
        }
        return false;
    }

    public static boolean hasExternalPush(PlayerData player) {
        return player.compensatedWorld.blockMotion.isActive()
                || MovementEntityCollisions.mayPush(player.movementSimulation.hardEntities(player), player.boundingBox);
    }

    private static Result calculate(PlayerData player, double x, double y, double z, double previousY,
                                    VectorData candidate, boolean setback) {
        SimpleCollisionBox start = player.boundingBox;
        float step = player.getMaxUpStep();
        ClientVersion version = player.getClientVersion();
        boolean xFirst = movesXFirst(version, x, z);
        BlockMotion motion = player.compensatedWorld.blockMotion;
        boolean canPush = candidate != null || setback;
        if (!canPush && x == 0 && y == 0 && z == 0) return new Result(new Vector3dm(), null, false);

        var snapshot = player.movementSimulation.hardEntities(player);
        boolean push = canPush && (motion.mayPush(start) || MovementEntityCollisions.mayPush(snapshot, start));
        if (!push && x == 0 && y == 0 && z == 0) return new Result(new Vector3dm(), null, false);

        SimpleCollisionBox entityQuery = entitySweep(version, start, x, y, z, step);
        boolean pointThree = step > 0 && (x != 0 || z != 0) && !player.lastOnGround
                && player.pointThreeEstimator.canTryPointThreeStep(candidate);
        boolean canFallAfterUnreportedMovement = candidate != null && candidate.isZeroPointZeroThree()
                && !player.inVehicle() && player.lastOnGround && (x != 0 || z != 0)
                && y < 0 && player.actualMovement.getY() < 0;
        double stepProbeDistance = PointThreeEstimator.stepProbeDistance(previousY);
        if (pointThree) {
            entityQuery.encompass(player.pointThreeEstimator.stepProbeBox(start).expandToCoordinate(0, -stepProbeDistance, 0));
        }
        if (push) entityQuery.expand(PUSH_QUERY_MARGIN);
        var worlds = MovementEntityCollisions.worlds(snapshot, entityQuery, start.minY, push);
        if (worlds == null) {
            if (setback) return null;
            if (candidate != null) player.movementSimulation.unresolvedCollision();
            worlds = List.of(List.of());
        }

        List<SimpleCollisionBox> pushBlocks = List.of();
        if (push) {
            pushBlocks = new ArrayList<>();
            Collisions.getCollisionBoxes(player, start.copy().expand(PUSH_QUERY_MARGIN), pushBlocks, false, start.minY);
        }
        List<SimpleCollisionBox> blocks = push ? null
                : collisionBlocks(player, start, blockSweep(version, start, x, y, z, step), candidate != null);
        Result best = null;
        double bestError = Double.MAX_VALUE;
        for (List<Collider> entities : worlds) {
            Vector3dm shove = push ? pushBeforeTravel(start, pushBlocks, entities, motion, xFirst) : null;
            SimpleCollisionBox moved = shove == null ? start : start.copy().offset(shove.getX(), shove.getY(), shove.getZ());
            if (shove != null && Math.max(Math.abs(shove.getY()), Math.max(Math.abs(shove.getX()), Math.abs(shove.getZ()))) > PUSH_QUERY_MARGIN) {
                if (setback) return null;
                player.movementSimulation.unresolvedCollision();
            }
            List<SimpleCollisionBox> travelBlocks = blocks == null
                    ? collisionBlocks(player, moved, blockSweep(version, moved, x, y, z, step), false) : blocks;
            SimpleCollisionBox entitySweep = entities.isEmpty() ? null : entitySweep(version, moved, x, y, z, step);
            List<SimpleCollisionBox> colliders = withEntities(travelBlocks, entities, entitySweep);
            Vector3dm direct = clip(moved, colliders, x, y, z, xFirst);
            Vector3dm clipped = tryStep(player, moved, colliders, entities, direct, x, y, z, step, pointThree, stepProbeDistance, xFirst);
            boolean stepped = direct != clipped;
            if (canFallAfterUnreportedMovement && !stepped && shove == null
                    && Math.abs(direct.getY()) <= SimpleCollisionBox.COLLISION_EPSILON) {
                clipped = clipAfterUnreportedMovement(version, start, colliders, x, y, z,
                        player.getMovementThreshold(), direct, player.actualMovement);
            }
            Result result = new Result(clipped, shove, stepped);

            if (setback) {
                if (best != null && (result.travel().distanceSquared(best.travel()) != 0
                        || result.displacement().distanceSquared(best.displacement()) != 0)) return null;
                best = result;
                continue;
            }

            double error = candidate == null ? clipped.lengthSquared() : result.displacement().distanceSquared(player.actualMovement);
            if (candidate != null && !result.stepped() && shove == null && player.wouldCollisionResultFlagGroundSpoof(y, clipped.getY())) error += 1;
            if (best == null || error < bestError) {
                best = result;
                bestError = error;
            }
        }
        return best;
    }

    private static Vector3dm clipAfterUnreportedMovement(ClientVersion version, SimpleCollisionBox start,
                                                        List<SimpleCollisionBox> colliders, double x, double y, double z,
                                                        double threshold, Vector3dm direct, Vector3dm actual) {
        // The unreported move may have cleared the ledge along one axis before the player turned.
        double fraction = Math.min(1, threshold / Math.hypot(x, z));
        Vector3dm alongMovement = new Vector3dm(x * fraction, 0, z * fraction);
        Vector3dm[] possibleMoves = x == 0 || z == 0 ? new Vector3dm[]{alongMovement} : new Vector3dm[]{
                alongMovement,
                new Vector3dm(Math.copySign(Math.min(Math.abs(x), threshold), x), 0, 0),
                new Vector3dm(0, 0, Math.copySign(Math.min(Math.abs(z), threshold), z))
        };

        Vector3dm best = direct;
        double bestError = direct.distanceSquared(actual);
        for (Vector3dm move : possibleMoves) {
            Vector3dm fall = clipAfterHorizontalMove(version, start, colliders, x, y, z, move);
            if (fall.getY() >= direct.getY()) continue;

            double error = fall.distanceSquared(actual);
            if (error < bestError) {
                best = fall;
                bestError = error;
            }
        }
        return best;
    }

    private static Vector3dm clipAfterHorizontalMove(ClientVersion version, SimpleCollisionBox start,
                                                    List<SimpleCollisionBox> colliders, double x, double y, double z,
                                                    Vector3dm move) {
        double priorX = move.getX();
        double priorZ = move.getZ();
        Vector3dm unreported = clip(start, colliders, priorX, 0, priorZ, movesXFirst(version, priorX, priorZ));
        SimpleCollisionBox shifted = start.copy().offset(unreported.getX(), 0, unreported.getZ());
        double remainingX = x - unreported.getX();
        double remainingZ = z - unreported.getZ();
        Vector3dm fall = clip(shifted, colliders, remainingX, y, remainingZ, movesXFirst(version, remainingX, remainingZ));

        // Keep the original component exactly when the remaining move was unobstructed.
        return new Vector3dm(fall.getX() == remainingX ? x : unreported.getX() + fall.getX(),
                fall.getY(), fall.getZ() == remainingZ ? z : unreported.getZ() + fall.getZ());
    }

    private static boolean movesXFirst(ClientVersion version, double x, double z) {
        return version.isOlderThan(ClientVersion.V_1_14) || Math.abs(x) >= Math.abs(z);
    }

    static SimpleCollisionBox entitySweep(ClientVersion version, SimpleCollisionBox start, double x, double y, double z, float step) {
        // Early clients query entities again for the lifted move. Java 26.3 includes the lift in the initial query.
        if (version.isOlderThan(ClientVersion.V_1_14)) {
            return blockSweep(version, start, x, y, z, step);
        }
        SimpleCollisionBox sweep = start.copy().expandToCoordinate(x, y, z);
        if (version.isNewerThanOrEquals(ClientVersion.V_26_3) && step > 0 && (x != 0 || z != 0)) sweep.maxY += step;
        return sweep;
    }

    private static SimpleCollisionBox blockSweep(ClientVersion version, SimpleCollisionBox start, double x, double y, double z, float step) {
        SimpleCollisionBox sweep = start.copy().expandToCoordinate(x, y, z);
        if (step > 0 && (x != 0 || z != 0)) {
            sweep.maxY = Math.max(sweep.maxY, start.maxY + step);
            if (version.isNewerThanOrEquals(ClientVersion.V_1_21)) {
                sweep.minY = Math.min(sweep.minY, start.minY - 1.0E-5F);
            }
        }
        return sweep;
    }

    private static List<SimpleCollisionBox> collisionBlocks(PlayerData player, SimpleCollisionBox start, SimpleCollisionBox sweep, boolean cache) {
        BlockMotion motion = player.compensatedWorld.blockMotion;
        if (cache && !motion.isActive() && player.movementSimulation.currentFrame() != null) {
            return player.movementSimulation.collisionBlocks(player, start, sweep);
        }
        List<SimpleCollisionBox> blocks = new ArrayList<>();
        Collisions.getCollisionBoxes(player, sweep, blocks, false, start.minY);
        motion.collect(sweep, blocks);
        return blocks;
    }

    private static List<SimpleCollisionBox> withEntities(List<SimpleCollisionBox> blocks, List<Collider> entities, SimpleCollisionBox sweep) {
        if (entities.isEmpty()) return blocks;
        List<SimpleCollisionBox> result = new ArrayList<>(blocks.size() + entities.size());
        result.addAll(blocks);
        for (Collider entity : entities) {
            if (sweep == null || entity.box().isCollided(sweep)) result.add(entity.box());
        }
        return result;
    }

    static Vector3dm pushBeforeTravel(SimpleCollisionBox start, List<SimpleCollisionBox> blocks,
                                     List<Collider> entities, BlockMotion motion, boolean xFirst) {
        List<SimpleCollisionBox> colliders = withEntities(blocks, entities, null);
        Vector3dm shove = motion.pushBeforeTravel(start, colliders, xFirst);
        SimpleCollisionBox moved = start.copy().offset(shove.getX(), shove.getY(), shove.getZ());
        for (Collider entity : entities) {
            if (!entity.touchesOpening(moved)) continue;
            var direction = entity.opening();
            double growth = entity.growth();
            Vector3dm clipped = clip(moved, colliders, growth * direction.getModX(), growth * direction.getModY(), growth * direction.getModZ(), xFirst);
            shove.add(clipped);
            moved.offset(clipped.getX(), clipped.getY(), clipped.getZ());
        }
        return shove.lengthSquared() > 0 ? shove : null;
    }

    private static Vector3dm tryStep(PlayerData player, SimpleCollisionBox start, List<SimpleCollisionBox> colliders, List<Collider> entities,
                                    Vector3dm direct, double x, double y, double z, float step, boolean pointThree,
                                    double stepProbeDistance, boolean xFirst) {
        if (step <= 0 || (direct.getX() == x && direct.getZ() == z)) return direct;
        var setback = player.getSetbackTeleportUtil().getRequiredSetBack();
        if (setback != null && setback.getTicksComplete() == 1) return direct;
        boolean down = direct.getY() != y && y < 0;
        if (!player.lastOnGround && !down) {
            if (!pointThree) return direct;
            SimpleCollisionBox probe = player.pointThreeEstimator.stepProbeBox(start);
            var blocks = collisionBlocks(player, probe, probe.copy().expandToCoordinate(0, -stepProbeDistance, 0), false);
            if (clip(probe, withEntities(blocks, entities, null), 0, -stepProbeDistance, 0, xFirst).getY() == -stepProbeDistance) {
                return direct;
            }
        }
        return step(player.getClientVersion(), start, colliders, direct, x, y, z, step, down, xFirst);
    }

    public record Result(Vector3dm travel, Vector3dm shove, boolean stepped) {
        public Vector3dm displacement() {
            return shove == null ? travel : travel.clone().add(shove);
        }
    }

    static Vector3dm step(ClientVersion version, SimpleCollisionBox start, List<SimpleCollisionBox> colliders,
                          Vector3dm direct, double x, double y, double z, float step, boolean down, boolean xFirst) {
        if (version.isNewerThanOrEquals(ClientVersion.V_1_21)) {
            double alreadyMoved = down ? direct.getY() : 0;
            var landed = start.copy().offset(0, alreadyMoved, 0);
            var probe = landed.copy().expandToCoordinate(x, step, z);
            if (!down) probe.minY -= 1.0E-5F;
            List<SimpleCollisionBox> stepBoxes = new ArrayList<>();
            for (SimpleCollisionBox collider : colliders) {
                if (collider.isIntersected(probe)) stepBoxes.add(collider);
            }
            for (float height : stepHeights(stepBoxes, landed.minY, step, direct.getY())) {
                Vector3dm attempt = clip(landed, stepBoxes, x, height, z, xFirst);
                if (horizontal(attempt) > horizontal(direct)) return attempt.setY(attempt.getY() + alreadyMoved);
            }
            return direct;
        }

        Vector3dm lifted = clip(start, colliders, x, step, z, xFirst);
        Vector3dm clearance = clip(start.copy().expandToCoordinate(x, 0, z), colliders, 0, step, 0, xFirst);
        if (clearance.getY() < step) {
            Vector3dm alternate = clip(start.copy().offset(0, clearance.getY(), 0), colliders, x, 0, z, xFirst).add(clearance);
            if (horizontal(alternate) > horizontal(lifted)) lifted = alternate;
        }
        if (horizontal(lifted) <= horizontal(direct)) return direct;
        var raised = start.copy().offset(lifted.getX(), lifted.getY(), lifted.getZ());
        double returnY = -lifted.getY() + (version.isNewerThanOrEquals(ClientVersion.V_1_14) ? y : 0);
        return lifted.add(clip(raised, colliders, 0, returnY, 0, xFirst));
    }

    private static float[] stepHeights(List<SimpleCollisionBox> boxes, double feet, float maximum, double clippedY) {
        FloatArraySet heights = new FloatArraySet();
        for (SimpleCollisionBox box : boxes) {
            for (double edge : box.getYPointPositions()) {
                float height = (float) (edge - feet);
                if (height >= 0 && height <= maximum && height != (float) clippedY) heights.add(height);
            }
        }
        float[] sorted = heights.toFloatArray();
        FloatArrays.unstableSort(sorted);
        return sorted;
    }

    static Vector3dm clip(SimpleCollisionBox start, List<SimpleCollisionBox> boxes, double x, double y, double z, boolean xFirst) {
        SimpleCollisionBox box = start.copy();
        for (SimpleCollisionBox collider : boxes) y = collider.collideY(box, y);
        box.offset(0, y, 0);
        if (xFirst) {
            for (SimpleCollisionBox collider : boxes) x = collider.collideX(box, x);
            box.offset(x, 0, 0);
            for (SimpleCollisionBox collider : boxes) z = collider.collideZ(box, z);
        } else {
            for (SimpleCollisionBox collider : boxes) z = collider.collideZ(box, z);
            box.offset(0, 0, z);
            for (SimpleCollisionBox collider : boxes) x = collider.collideX(box, x);
        }
        return new Vector3dm(x, y, z);
    }

    private static double horizontal(Vector3dm vector) {
        return vector.getX() * vector.getX() + vector.getZ() * vector.getZ();
    }
}
