package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

@CheckData(name = "ScaffoldF", description = "Repeated rapid placements against recently placed supports", setback = -1)
public final class ScaffoldF extends Check {
    private static final long MIN_PLACEMENT_GAP = TimeUnit.MILLISECONDS.toNanos(20);
    private static final long MAX_PLACEMENT_GAP = TimeUnit.MILLISECONDS.toNanos(450);

    private ScaffoldPlacement last;
    private ScaffoldPlacement previous;
    private int count;
    private double score;

    public ScaffoldF(PlayerData player) {
        super(player);
    }

    boolean isTracking() {
        return isDetectionEnabled();
    }

    void onPlaceConfirmed(ScaffoldPlacement placement) {
        if (!isTracking() || player.serverTickFrozen) {
            reset();
            return;
        }
        double tickScale = player.serverTickRate / 20.0;
        long gap = last == null ? 0 : Math.round((placement.nanos() - last.nanos()) * tickScale);
        if (gap < MIN_PLACEMENT_GAP || gap > MAX_PLACEMENT_GAP || !continuesBridge(placement)) {
            reset();
            last = placement;
            count = 1;
            return;
        }

        double millis = gap / 1_000_000.0;
        score = Math.max(0, score - millis / 160.0);
        if (placement.grounded() && last.grounded() && millis <= 160) {
            double weight = placement.turn() >= 25 ? 2.0 : 1.15;
            if (placement.placed().x - placement.support().x != last.placed().x - last.support().x
                    || placement.placed().z - placement.support().z != last.placed().z - last.support().z) {
                weight *= 0.6;
            }
            score += weight;
        }
        previous = last;
        last = placement;
        if (++count >= 8 && score >= 8) {
            int placements = count;
            double totalScore = score;
            count = 1;
            score = 0;
            flagAndAlert(String.format(Locale.ROOT, "placements=%d, score=%.2f", placements, totalScore));
        }
    }

    private boolean continuesBridge(ScaffoldPlacement placement) {
        Vector3i support = placement.support();
        Vector3i placed = placement.placed();
        if (placed.y != support.y || Math.abs(placed.x - support.x) + Math.abs(placed.z - support.z) != 1
                || placed.equals(last.placed()) || previous != null && placed.equals(previous.placed())) return false;
        return support.equals(last.placed()) || previous != null && support.equals(previous.placed());
    }

    void reset() {
        last = null;
        previous = null;
        score = 0;
        count = 0;
    }
}
