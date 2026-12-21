package cc.watchneko.utils.nmsutil;

import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementBlockShapes;
import cc.watchneko.utils.collisions.CollisionData;
import cc.watchneko.utils.collisions.datatypes.CollisionBox;
import cc.watchneko.utils.collisions.datatypes.ComplexCollisionBox;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.HitData;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.raycast.BlockTraversal;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext;
import cc.watchneko.utils.nmsutil.raycast.RaycastCompleteness;
import cc.watchneko.utils.nmsutil.raycast.RaySegment;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;
import lombok.experimental.UtilityClass;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

@UtilityClass
public class WorldRayTrace {
    public record BlockHitResult(HitData hit, RaycastCompleteness failure) {
        public static BlockHitResult miss() {
            return new BlockHitResult(null, null);
        }

        public static BlockHitResult unknown(RaycastCompleteness failure) {
            return new BlockHitResult(null, failure);
        }

        public boolean known() {
            return failure == null;
        }
    }

    public sealed interface Selection permits BlockTarget, TiedTargets, Incomplete, Empty {}
    public record BlockTarget(Vector3i position, int stateId, int firstCoverRank, RaySegment.Hit hit) implements Selection {}
    public record TiedTargets(List<BlockTarget> targets) implements Selection {
        public TiedTargets {
            targets = List.copyOf(targets);
        }
    }
    public record Incomplete(RaycastCompleteness reason) implements Selection {}
    // No intersection on this segment. Action completeness is checked separately.
    public enum Empty implements Selection { INSTANCE }
    public record Observation(Selection nearest, boolean targetVisited, RaySegment.Hit targetHit) {}
    public record CandidateSet(List<Observation> results, boolean candidatesComplete) {
        public CandidateSet {
            results = List.copyOf(results);
        }
    }

    static final class Nearest {
        private final List<BlockTarget> hits = new ArrayList<>(2);
        private final Vector3i target;
        private boolean visited;
        private RaySegment.Hit targetHit;

        Nearest(Vector3i target) {
            this.target = target;
        }

        void accept(int x, int y, int z, int stateId, int rank, RaySegment.Hit hit) {
            if (target != null && target.x == x && target.y == y && target.z == z) {
                visited = true;
                targetHit = hit;
            }
            if (hit == null) return;
            if (!hits.isEmpty()) {
                double best = hits.get(0).hit().t();
                if (hit.t() > best) return;
                if (hit.t() < best) hits.clear();
            }
            hits.add(new BlockTarget(new Vector3i(x, y, z), stateId, rank, hit));
        }

        Observation finish() {
            Selection selection = switch (hits.size()) {
                case 0 -> Empty.INSTANCE;
                case 1 -> hits.get(0);
                default -> new TiedTargets(hits);
            };
            return new Observation(selection, visited, targetHit);
        }
    }

    public static Selection traceSelectionSegment(PlayerData player, StateType heldItem, RaySegment ray, RaySegment.Scratch scratch) {
        return trace(player, heldItem, ray, scratch, null).nearest();
    }

    /** Only resolved AABBs survive the packet callback. A replay never reads the live world. */
    public static final class SelectionSnapshot {
        private record Owner(int state, CollisionBox shape) {}
        private final Map<Vector3i, Owner> owners = new HashMap<>();
        private RaycastCompleteness failure;

        public static SelectionSnapshot capture(PlayerData player, RaycastContext context) {
            var snapshot = new SelectionSnapshot();
            if (context.profile().client() != player.getClientVersion()) {
                snapshot.failure = RaycastCompleteness.CLIENT_VERSION_CHANGED;
                return snapshot;
            }
            return player.compensatedWorld.withRayRead(read -> {
                for (var ray : context.candidates()) {
                    boolean complete = BlockTraversal.visitHalo(ray, 2048, (x, y, z, rank) -> {
                        var pos = new Vector3i(x, y, z);
                        if (snapshot.owners.containsKey(pos)) return true;
                        if (snapshot.owners.size() >= 2048) return false;
                        var block = player.compensatedWorld.getBlock(pos);
                        if (read.getFailure() != null) return false;
                        var shape = block.getType().isAir() ? null
                                : MovementBlockShapes.selection(player, context.heldItem(), block, x, y, z);
                        snapshot.store(pos, block.getGlobalId(), shape);
                        return read.getFailure() == null;
                    });
                    if (!complete) {
                        snapshot.failure = read.getFailure() != null ? read.getFailure() : RaycastCompleteness.QUERY_BUDGET_EXHAUSTED;
                        break;
                    }
                }
                return snapshot;
            });
        }

        void store(Vector3i pos, int state, CollisionBox shape) {
            CollisionBox frozen = null;
            if (shape instanceof SimpleCollisionBox box) frozen = box.copy();
            else if (shape != null) {
                var parts = new ArrayList<SimpleCollisionBox>();
                shape.downCast(parts);
                var boxes = new ComplexCollisionBox(parts.size());
                for (var part : parts) boxes.add(part.copy());
                frozen = boxes;
            }
            owners.put(pos, new Owner(state, frozen));
        }

        public CandidateSet trace(RaycastContext context, RaySegment.Scratch scratch, Vector3i target) {
            if (failure != null) return new CandidateSet(List.of(incomplete(failure)), false);
            List<Observation> results = new ArrayList<>(context.candidates().size());
            for (var ray : context.candidates()) results.add(trace(ray, scratch, target));
            return new CandidateSet(results, context.incomplete().isEmpty());
        }

        Observation trace(RaySegment ray, RaySegment.Scratch scratch, Vector3i target) {
            var nearest = new Nearest(target);
            boolean complete = BlockTraversal.visitHalo(ray, 2048, (x, y, z, rank) -> {
                var owner = owners.get(new Vector3i(x, y, z));
                if (owner == null) return false;
                nearest.accept(x, y, z, owner.state(), rank, owner.shape() == null ? null : scratch.intersect(ray, owner.shape()));
                return true;
            });
            return complete ? nearest.finish() : incomplete(RaycastCompleteness.WORLD_SNAPSHOT_INCOMPLETE);
        }
    }

    private static Observation incomplete(RaycastCompleteness reason) {
        return new Observation(new Incomplete(reason), false, null);
    }

    private static Observation trace(PlayerData player, StateType heldItem, RaySegment ray, RaySegment.Scratch scratch,
                                     Vector3i target) {
        return player.compensatedWorld.withRayRead(read -> {
            Nearest nearest = new Nearest(target);
            boolean finished = BlockTraversal.visitHalo(ray, 2048, (x, y, z, rank) -> {
                WrappedBlockState block = player.compensatedWorld.getBlock(x, y, z);
                if (read.getFailure() != null) return false;
                RaySegment.Hit hit = block.getType().isAir() ? null
                        : scratch.intersect(ray, MovementBlockShapes.selection(player, heldItem, block, x, y, z));
                if (read.getFailure() != null) return false;
                nearest.accept(x, y, z, block.getGlobalId(), rank, hit);
                return true;
            });
            if (read.getFailure() != null) return incomplete(read.getFailure());
            if (!finished) return incomplete(RaycastCompleteness.QUERY_BUDGET_EXHAUSTED);
            return nearest.finish();
        });
    }

    public enum PickProfile { PLACE, POUR_BUCKET, FILL_BUCKET, LILY_PAD }

    public static HitData getNearestBlockHitResult(PlayerData player, PickProfile profile) {
        return getNearestBlockHitResultDetailed(player, profile).hit();
    }

    public static BlockHitResult getNearestBlockHitResultDetailed(PlayerData player, PickProfile profile) {
        return switch (profile) {
            case PLACE -> getNearestBlockHitResultDetailed(player, null, true, false, false);
            case POUR_BUCKET -> getNearestBlockHitResultDetailed(player, StateTypes.AIR, false, true, true);
            case FILL_BUCKET, LILY_PAD -> getNearestBlockHitResultDetailed(player, null, true, false, true);
        };
    }

    public static HitData getNearestBlockHitResult(PlayerData player, StateType heldItem, boolean sourcesHaveHitbox, boolean fluidPlacement, boolean itemUsePlacement) {
        return getNearestBlockHitResultDetailed(player, heldItem, sourcesHaveHitbox, fluidPlacement, itemUsePlacement).hit();
    }

    public static BlockHitResult getNearestBlockHitResultDetailed(PlayerData player, StateType heldItem,
                                                                  boolean sourcesHaveHitbox, boolean fluidPlacement,
                                                                  boolean itemUsePlacement) {
        return player.compensatedWorld.withRayRead(read -> {
            HitData hit = player.compensatedWorld.withSelectionSnapshot(() ->
                    traceSelection(player, heldItem, sourcesHaveHitbox, fluidPlacement, itemUsePlacement));
            return read.getFailure() == null ? new BlockHitResult(hit, null) : BlockHitResult.unknown(read.getFailure());
        });
    }

    private static HitData traceSelection(PlayerData player, StateType heldItem, boolean sources, boolean placingFluid, boolean itemUse) {
        Vector3d startingPos = new Vector3d(player.x, player.y + player.getEyeHeight(), player.z);
        Ray trace = new Ray(player, startingPos.getX(), startingPos.getY(), startingPos.getZ(), player.xRot, player.yRot);
        final double distance = itemUse && player.getClientVersion().isOlderThan(ClientVersion.V_1_20_5) ? 5 : player.compensatedEntities.self.getAttributeValue(Attributes.BLOCK_INTERACTION_RANGE);
        Vector3dm endVec = trace.getPointAtDistance(distance);
        Vector3d endPos = new Vector3d(endVec.getX(), endVec.getY(), endVec.getZ());

        RaySegment ray = new RaySegment(startingPos, endPos);
        RaySegment.Scratch scratch = new RaySegment.Scratch();
        return BlockTraversal.first(startingPos, endPos, (x, y, z) -> {
            WrappedBlockState block = player.compensatedWorld.getBlock(x, y, z);
            if (placingFluid && player.getClientVersion().isOlderThan(ClientVersion.V_1_13) && CollisionData.getData(block.getType())
                    .getMovementCollisionBox(player, player.getClientVersion(), block, x, y, z).isNull()) {
                return null;
            }

            RaySegment.Hit hit = scratch.intersect(ray, MovementBlockShapes.selection(player, heldItem, block, x, y, z));
            if (hit == null && sources &&
                    (player.compensatedWorld.isWaterSourceBlock(x, y, z)
                            || player.compensatedWorld.getLavaFluidLevelAt(x, y, z) == (8 / 9f))) {
                double waterHeight = player.getClientVersion().isOlderThan(ClientVersion.V_1_13) ? 1
                        : player.compensatedWorld.getFluidLevelAt(x, y, z);
                SimpleCollisionBox box = new SimpleCollisionBox(x, y, z, x + 1, y + waterHeight, z + 1);

                hit = scratch.intersect(ray, box);
            }
            if (hit == null) return null;
            Vector3d point = hit.point();
            return new HitData(new Vector3i(x, y, z), new Vector3dm(point.x, point.y, point.z), hit.face(), block);
        });
    }

    public static HitData traverseBlocks(PlayerData player, Vector3d start, Vector3d end, BiFunction<WrappedBlockState, Vector3i, HitData> predicate) {
        return BlockTraversal.first(start, end, (x, y, z) ->
                predicate.apply(player.compensatedWorld.getBlock(x, y, z), new Vector3i(x, y, z)));
    }
}
