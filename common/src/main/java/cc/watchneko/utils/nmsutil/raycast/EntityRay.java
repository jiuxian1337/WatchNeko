package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.nmsutil.WorldRayTrace.*;
import cc.watchneko.utils.nmsutil.raycast.RotationRaycast.Verdict;

import java.util.List;
import java.util.function.Function;

public final class EntityRay {
    private EntityRay() {}

    public static Verdict evaluate(List<RaySegment> rays, List<SimpleCollisionBox> boxes, SimpleCollisionBox envelope,
                                   RaySegment.Scratch scratch, Function<RaySegment, Selection> trace) {
        if (boxes.isEmpty()) return Verdict.UNKNOWN;
        Verdict result = null;
        for (var ray : rays) {
            Selection nearest = null;
            for (var box : boxes) {
                Verdict current;
                if (ray.startsInside(box)) current = Verdict.POSSIBLE_HIT;
                else {
                    var hit = scratch.intersect(ray, box);
                    if (hit == null) current = Verdict.DEFINITE_MISS;
                    else {
                        if (nearest == null) nearest = trace.apply(ray);
                        current = compare(hit.t(), nearest);
                    }
                }
                result = result == null ? current : result.merge(current);
                if (result == Verdict.POSSIBLE_HIT) return result;
            }
            // Continuous interpolation can pass through a gap between discrete steps.
            if (envelope != null && result != Verdict.DEFINITE_HIT
                    && (ray.startsInside(envelope) || scratch.intersect(ray, envelope) != null)) return Verdict.POSSIBLE_HIT;
        }
        return result == null ? Verdict.UNKNOWN : result;
    }

    private static Verdict compare(double entityT, Selection nearest) {
        if (nearest instanceof Incomplete) return Verdict.UNKNOWN;
        if (nearest instanceof Empty) return Verdict.DEFINITE_HIT;
        double blockT = (nearest instanceof BlockTarget block ? block : ((TiedTargets) nearest).targets().get(0)).hit().t();
        if (blockT == entityT) return Verdict.POSSIBLE_HIT;
        return blockT < entityT ? Verdict.DEFINITE_MISS : Verdict.DEFINITE_HIT;
    }
}
