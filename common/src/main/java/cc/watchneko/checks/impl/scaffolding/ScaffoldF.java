package cc.watchneko.checks.impl.scaffolding;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.impl.scaffolding.ScaffoldProcessor.Placement;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

@CheckData(name = "ScaffoldF", description = "Repeated rapid placements against recently placed supports",
        experimental = true, requiresExperimentalChecks = false, requiresExactPunishmentMatch = true, setback = -1)
public final class ScaffoldF extends Check {
    private final Chain chain = new Chain();
    private volatile Settings settings;
    private Settings appliedSettings;

    public ScaffoldF(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        settings = new Settings(config.getBooleanElse("ScaffoldF.enabled", true));
    }

    boolean isTracking() {
        return settings.enabled() && isEnabled() && !isExemptPermission();
    }

    void onPlaceConfirmed(Placement confirmed) {
        Settings current = settings;
        if (current != appliedSettings) {
            reset();
            appliedSettings = current;
        }
        if (!isTracking()) {
            reset();
            return;
        }
        Match match = chain.accept(confirmed);
        if (match != null) {
            flagAndAlert(String.format(Locale.ROOT, "placements=%d, score=%.2f", match.placements(), match.score()));
        }
    }

    void reset() {
        chain.reset();
    }

    private record Settings(boolean enabled) {}

    record Match(int placements, double score) {}

    static final class Chain {
        private static final long MIN_PLACEMENT_GAP = TimeUnit.MILLISECONDS.toNanos(20);
        private Placement last;
        private Placement previous;
        private int count;
        private double score;

        Match accept(Placement placement) {
            long gap = last == null ? 0 : placement.nanos() - last.nanos();
            if (gap < MIN_PLACEMENT_GAP || gap > TimeUnit.MILLISECONDS.toNanos(450) || !continuesBridge(placement)) {
                reset();
                last = placement;
                count = 1;
                return null;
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
                Match match = new Match(count, score);
                count = 1;
                score = 0;
                return match;
            }
            return null;
        }

        private boolean continuesBridge(Placement placement) {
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
}
