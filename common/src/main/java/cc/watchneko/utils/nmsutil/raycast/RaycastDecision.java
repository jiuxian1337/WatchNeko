package cc.watchneko.utils.nmsutil.raycast;

import java.util.List;
import java.util.Set;

public record RaycastDecision(Result result, RaycastContext context, List<RaycastHit> candidates,
                              Set<RaycastCompleteness> incomplete, Set<Result> outcomes, List<Sample> samples,
                              Metrics metrics) {
    public enum Result {
        MATCH, POSSIBLE_HIT, WRONG_FACE, OCCLUDED, WRONG_TARGET, OUT_OF_RANGE, MISS, UNKNOWN
    }

    public record Sample(RaySegment ray, RaycastHit hit, Result outcome, int blockOwnerRank, int blockFaces,
                         List<RaycastHit> targetIntersections, RaycastHit rangeRejected, boolean originWindowResolved) {
        public Sample {
            targetIntersections = List.copyOf(targetIntersections);
        }
    }

    public record Metrics(int rays, int cells, int ownerVisits, int owners, int boxTests, int entityBoxes,
                          long nanos, long allocatedBytes) {}

    public RaycastDecision {
        candidates = List.copyOf(candidates);
        incomplete = Set.copyOf(incomplete);
        outcomes = Set.copyOf(outcomes);
        samples = List.copyOf(samples);
    }

    public long actionOrdinal() {
        return context.frame().order();
    }

    public boolean definiteMatch() {
        return result == Result.MATCH && incomplete.isEmpty();
    }

    public boolean definiteFailure() {
        return incomplete.isEmpty() && isDefiniteFailure(result);
    }

    static boolean isDefiniteFailure(Result result) {
        return switch (result) {
            case WRONG_FACE, OCCLUDED, WRONG_TARGET, OUT_OF_RANGE, MISS -> true;
            default -> false;
        };
    }

    public RaycastDecision(Result result, RaycastContext context, List<RaycastHit> candidates,
                           Set<RaycastCompleteness> incomplete, Set<Result> outcomes) {
        this(result, context, candidates, incomplete, outcomes, List.of(), null);
    }

    public RaycastDecision(Result result, RaycastContext context, List<RaycastHit> candidates,
                           Set<RaycastCompleteness> incomplete) {
        this(result, context, candidates, incomplete, Set.of(result));
    }
}
