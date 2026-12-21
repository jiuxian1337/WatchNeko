package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.nmsutil.Ray;
import cc.watchneko.utils.nmsutil.WorldRayTrace;
import cc.watchneko.utils.nmsutil.WorldRayTrace.*;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext.Action;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Set;

/** Resolve receive-time geometry before prediction can replace the clicked block. */
public record RotationRaycast(RaycastContext context, Vector3i target,
                              BlockFace face, int sequence, Verdict received) {
    private static final boolean SHADOW_LOG = Boolean.getBoolean("watchneko.raycast-shadow-log");

    public enum Verdict {
        DEFINITE_HIT, POSSIBLE_HIT, DEFINITE_MISS, UNKNOWN;

        public Verdict merge(Verdict other) {
            if (this == other) return this;
            if (this == DEFINITE_HIT || other == DEFINITE_HIT || this == POSSIBLE_HIT || other == POSSIBLE_HIT)
                return POSSIBLE_HIT;
            return UNKNOWN;
        }
    }

    public static RotationRaycast capture(PlayerData player, Action action, StateType heldItem, Vector3i target,
                                          BlockFace face, int sequence) {
        return sample(player, RaycastContext.Profile.of(player, action), heldItem, target, face, sequence, null);
    }

    public Verdict replay(PlayerData player) {
        var profile = context.profile();
        if (!profile.equals(RaycastContext.Profile.of(player, profile.action()))) return Verdict.UNKNOWN;
        // A later selection snapshot cannot certify the receive-time world.
        if (SHADOW_LOG) sample(player, profile, context.heldItem(), target, face, sequence, context.frame());
        return received.merge(Verdict.UNKNOWN);
    }

    private static RotationRaycast sample(PlayerData player, RaycastContext.Profile profile, StateType heldItem,
                                          Vector3i target, BlockFace face, int sequence, RaycastContext.Frame original) {
        ClientVersion version = profile.client();
        double[] eyes = player.getPossibleEyeHeights();
        double range = player.compensatedEntities.self.getAttributeValue(Attributes.BLOCK_INTERACTION_RANGE);
        List<RaySegment> rays = new ArrayList<>(eyes.length * 3);
        addLook(player, rays, eyes, range, player.xRot, player.yRot);
        if (version.isNewerThanOrEquals(ClientVersion.V_1_8) && player.lastXRot != player.xRot)
            addLook(player, rays, eyes, range, player.lastXRot, player.yRot);
        if (version.isNewerThanOrEquals(ClientVersion.V_1_9) && player.lastYRot != player.yRot)
            addLook(player, rays, eyes, range, player.lastXRot, player.lastYRot);

        var context = new RaycastContext(profile, RaycastContext.Frame.of(player), heldItem, rays,
                original == null ? Set.of() : Set.of(RaycastCompleteness.WORLD_SNAPSHOT_INCOMPLETE));
        RaySegment.Scratch scratch = new RaySegment.Scratch();
        CandidateSet set = WorldRayTrace.traceSelectionCandidates(player, context, scratch, target);
        Verdict result = evaluate(set, profile.action(), target, face);
        if (SHADOW_LOG) {
            long actionId = original == null ? context.frame().order() : original.order();
            var counts = new EnumMap<Outcome, Integer>(Outcome.class);
            for (Observation ray : set.results()) counts.merge(outcome(ray, profile.action(), face), 1, Integer::sum);
            LogUtil.info("Raycast actionId=" + actionId + " sequence=" + sequence + " phase=" + (original == null ? "receive" : "replay")
                    + " profile=" + profile + " frame=" + context.frame() + " rays=" + rays.size()
                    + " legacy=" + legacyHit(player, eyes, target, rays, scratch) + " result=" + result
                    + " outcomes=" + counts + " incomplete=" + context.incomplete()
                    + " reads=" + set.results().stream().map(Observation::nearest).filter(Incomplete.class::isInstance)
                    .map(Incomplete.class::cast).map(Incomplete::reason).distinct().toList());
        }
        return new RotationRaycast(context, target, face, sequence, result);
    }

    private static void addLook(PlayerData player, List<RaySegment> rays, double[] eyes, double range, float yaw, float pitch) {
        var delta = Ray.calculateDirection(player, yaw, pitch).multiply(range);
        for (double eye : eyes) {
            Vector3d start = new Vector3d(player.x, player.y + eye, player.z);
            rays.add(new RaySegment(start, new Vector3d(start.x + delta.getX(), start.y + delta.getY(), start.z + delta.getZ())));
        }
    }

    enum Outcome { HIT, OCCLUDED, WRONG_FACE, SHAPE_MISS, OUTSIDE_SCAN, TIE, INCOMPLETE }

    static Outcome outcome(Observation ray, Action action, BlockFace face) {
        if (ray.nearest() instanceof Incomplete) return Outcome.INCOMPLETE;
        if (!ray.targetVisited()) return Outcome.OUTSIDE_SCAN;
        if (ray.targetHit() == null) return Outcome.SHAPE_MISS;
        boolean tied = ray.nearest() instanceof TiedTargets;
        var first = tied ? ((TiedTargets) ray.nearest()).targets().get(0) : (BlockTarget) ray.nearest();
        if (first.hit().t() < ray.targetHit().t()) return Outcome.OCCLUDED;
        if (tied) return Outcome.TIE;
        if (action == Action.BLOCK_PLACE) {
            if (!ray.targetHit().includes(face)) return Outcome.WRONG_FACE;
            if (Integer.bitCount(ray.targetHit().faces()) > 1) return Outcome.TIE;
        }
        return Outcome.HIT;
    }

    static Verdict evaluate(CandidateSet set, Action action, Vector3i target, BlockFace face) {
        Verdict result = null;
        for (Observation ray : set.results()) {
            Selection selection = ray.nearest();
            Verdict current;
            if (selection instanceof Incomplete) current = Verdict.UNKNOWN;
            else if (selection instanceof TiedTargets tied) {
                current = Verdict.UNKNOWN;
                for (BlockTarget hit : tied.targets()) {
                    if (matches(hit, action, target, face)) current = Verdict.POSSIBLE_HIT;
                }
            } else if (selection instanceof BlockTarget hit && matches(hit, action, target, face)) {
                current = action == Action.BLOCK_PLACE && Integer.bitCount(hit.hit().faces()) > 1
                        ? Verdict.POSSIBLE_HIT : Verdict.DEFINITE_HIT;
            } else current = Verdict.DEFINITE_MISS;
            result = result == null ? current : result.merge(current);
        }
        if (result == null) return Verdict.UNKNOWN;
        return set.candidatesComplete() ? result : result.merge(Verdict.UNKNOWN);
    }

    private static boolean matches(BlockTarget hit, Action action, Vector3i target, BlockFace face) {
        return hit.position().equals(target) && (action == Action.BLOCK_BREAK || hit.hit().includes(face));
    }

    private static boolean legacyHit(PlayerData player, double[] eyes, Vector3i target, List<RaySegment> rays, RaySegment.Scratch scratch) {
        SimpleCollisionBox box = new SimpleCollisionBox(target);
        double min = Double.MAX_VALUE, max = Double.MIN_VALUE;
        for (double eye : eyes) {
            min = Math.min(min, eye);
            max = Math.max(max, eye);
        }
        SimpleCollisionBox origins = new SimpleCollisionBox(player.x, player.y + min, player.z, player.x, player.y + max, player.z);
        origins.expand(player.getMovementThreshold());
        if (origins.isIntersected(box)) return true;
        for (RaySegment ray : rays) if (scratch.intersect(ray, box) != null) return true;
        return false;
    }
}
