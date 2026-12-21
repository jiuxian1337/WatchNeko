package cc.watchneko.utils.nmsutil;

import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementBlockShapes;
import cc.watchneko.utils.collisions.CollisionData;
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
import java.util.List;
import java.util.function.BiFunction;

@UtilityClass
public class WorldRayTrace {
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

    public static CandidateSet traceSelectionCandidates(PlayerData player, RaycastContext context, RaySegment.Scratch scratch,
                                                         Vector3i target) {
        if (context.profile().client() != player.getClientVersion()) {
            return new CandidateSet(List.of(incomplete(RaycastCompleteness.CLIENT_VERSION_CHANGED)), false);
        }
        List<Observation> results = new ArrayList<>(context.candidates().size());
        for (RaySegment ray : context.candidates()) {
            results.add(trace(player, context.heldItem(), ray, scratch, target));
        }
        return new CandidateSet(results, context.incomplete().isEmpty());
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
        return switch (profile) {
            case PLACE -> getNearestBlockHitResult(player, null, true, false, false);
            case POUR_BUCKET -> getNearestBlockHitResult(player, StateTypes.AIR, false, true, true);
            case FILL_BUCKET, LILY_PAD -> getNearestBlockHitResult(player, null, true, false, true);
        };
    }

    public static HitData getNearestBlockHitResult(PlayerData player, StateType heldItem, boolean sourcesHaveHitbox, boolean fluidPlacement, boolean itemUsePlacement) {
        return player.compensatedWorld.withSelectionSnapshot(() ->
                traceSelection(player, heldItem, sourcesHaveHitbox, fluidPlacement, itemUsePlacement));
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
