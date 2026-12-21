package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.Ray;
import cc.watchneko.utils.nmsutil.WorldRayTrace;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.util.Vector3d;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static cc.watchneko.utils.nmsutil.raycast.RaycastCompleteness.*;

/** One observed eye/look. Unverified client ordering retains all competing hits. */
public final class CrosshairPicker {
    private CrosshairPicker() {}

    public sealed interface Target permits Candidate, NoTarget, AmbiguousTarget {}
    public sealed interface Candidate extends Target permits BlockTarget, EntityTarget {}
    public record BlockTarget(WorldRayTrace.BlockTarget selection, RaycastContext.Profile profile) implements Candidate {}
    public record EntityTarget(int id, EntityType type, int boxIndex, Vector3d point) implements Candidate {}
    public enum NoTarget implements Target { INSTANCE }
    public record AmbiguousTarget(List<Candidate> candidates, Set<RaycastCompleteness> incomplete) implements Target {
        public AmbiguousTarget {
            candidates = List.copyOf(candidates);
            incomplete = Set.copyOf(incomplete);
        }
    }

    public static Target pick(PlayerData player, StateType heldItem) {
        var profile = RaycastContext.Profile.of(player, RaycastContext.Action.CROSSHAIR);
        var entities = player.compensatedEntities;
        var eye = new Vector3dm(player.x, player.y + player.getEyeHeight(), player.z);
        var look = Ray.calculateDirection(player, player.xRot, player.yRot);
        var blockRay = RaySegment.from(eye, look, entities.self.getAttributeValue(Attributes.BLOCK_INTERACTION_RANGE));
        var entityRay = RaySegment.from(eye, look, entities.self.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE));
        var scratch = new RaySegment.Scratch();
        var hits = new ArrayList<Candidate>();
        var reasons = EnumSet.noneOf(RaycastCompleteness.class);
        reasons.addAll(profile.incomplete());
        var selection = WorldRayTrace.traceSelectionSegment(player, heldItem, blockRay, scratch);
        if (selection instanceof WorldRayTrace.BlockTarget block) hits.add(new BlockTarget(block, profile));
        else if (selection instanceof WorldRayTrace.TiedTargets tied) {
            for (var block : tied.targets()) hits.add(new BlockTarget(block, profile));
        } else if (selection instanceof WorldRayTrace.Incomplete missing) reasons.add(missing.reason());

        if (!entities.entitiesRemovedThisTick.isEmpty() || !entities.entityMap.keySet().containsAll(entities.serverPositionsMap.keySet()))
            reasons.add(ENTITY_CANDIDATES_INCOMPLETE);
        var boxes = new ArrayList<SimpleCollisionBox>(4);
        int remaining = 2048;
        for (var entry : entities.entityMap.int2ObjectEntrySet()) {
            var entity = entry.getValue();
            if (entry.getIntKey() == player.entityID || !entity.canHit()) continue;
            if (!entity.collectMovementBoxes(boxes)) {
                reasons.add(ENTITY_CANDIDATES_INCOMPLETE);
                continue;
            }
            remaining -= boxes.size();
            if (remaining < 0) {
                reasons.add(QUERY_BUDGET_EXHAUSTED);
                break;
            }
            collect(entityRay, scratch, entry.getIntKey(), entity.type, boxes, hits, reasons);
        }
        return resolve(hits, reasons);
    }

    static void collect(RaySegment ray, RaySegment.Scratch scratch, int id, EntityType type,
                        List<SimpleCollisionBox> boxes, List<Candidate> hits, Set<RaycastCompleteness> reasons) {
        int before = hits.size();
        for (int i = 0; i < boxes.size(); i++) {
            var box = boxes.get(i);
            if (ray.startsInside(box)) {
                hits.add(new EntityTarget(id, type, i, ray.start()));
                reasons.add(UNKNOWN_PROFILE);
                continue;
            }
            var hit = scratch.intersect(ray, box);
            if (hit != null) hits.add(new EntityTarget(id, type, i, hit.point()));
        }
        if (hits.size() > before && hits.size() - before < boxes.size()) reasons.add(TIME_OR_ORIGIN_INCOMPLETE);
    }

    static Target resolve(List<Candidate> hits, Set<RaycastCompleteness> reasons) {
        if (reasons.isEmpty()) {
            if (hits.isEmpty()) return NoTarget.INSTANCE;
            if (hits.size() == 1 && (!(hits.get(0) instanceof BlockTarget block)
                    || Integer.bitCount(block.selection().hit().faces()) == 1)) return hits.get(0);
        }
        return new AmbiguousTarget(hits, reasons);
    }
}
