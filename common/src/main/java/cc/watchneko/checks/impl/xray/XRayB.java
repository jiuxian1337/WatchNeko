package cc.watchneko.checks.impl.xray;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.util.Vector3i;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@CheckData(name = "XRayB", alternativeName = "XRayE", description = "Irregular excavation paths between newly exposed ore veins", setback = -1)
public final class XRayB extends Check {
    private final Map<Vector3i, MiningSample.@Nullable AirSample> excavated = new LinkedHashMap<>();
    private Vector3i previousOre;
    private long started;
    private long lastBreak;
    private double score;
    private int fakeCaveTriggers;
    private long fakeCaveStarted;

    public XRayB(PlayerData player) {
        super(player);
    }

    void observe(XRaySettings.Path config, UUID world, Vector3i position, long now, MiningSample sample,
                 @Nullable Long enclosedStart) {
        if ((previousOre != null || score != 0) && now - lastBreak >= config.cleanupNanos()) {
            interruptPath();
            score = 0;
        } else if (previousOre != null && now - started >= config.cleanupNanos()) {
            interruptPath();
        }
        lastBreak = now;
        MiningSample.Ore ore = sample.ore();
        if (ore == null || !config.targets().includes(sample.material())
                || ore.discovery() == MiningSample.Discovery.PREVIOUS) {
            if (previousOre != null && !excavated.containsKey(position)) {
                if (excavated.size() == config.maxBlocks()) interruptPath();
                else excavated.put(position, sample.nearbyAir());
            }
            return;
        }
        boolean enclosed = ore.discovery() == MiningSample.Discovery.FIRST
                && ore.pathEnvironment() == MiningSample.Environment.ENCLOSED;
        if (enclosed) {
            evaluate(config, world, position, now, sample, ore.reveal(), enclosedStart);
        }
        interruptPath();
        if (enclosed) {
            previousOre = position;
            started = now;
        }
    }

    private void evaluate(XRaySettings.Path settings, UUID world, Vector3i ore, long now, MiningSample sample,
                          @Nullable MiningSample.Reveal reveal, @Nullable Long enclosedStart) {
        if (previousOre == null || reveal == null || reveal.nanos() < started
                || !excavated.containsKey(reveal.openedAt()) || excavated.size() < settings.minBlocks()) {
            return;
        }
        MiningPath.Metrics metrics = MiningPath.measure(previousOre, ore, reveal.openedAt(), excavated.keySet(),
                settings.yShiftMin());
        if (metrics == null || metrics.blocks() < settings.minBlocks()) return;
        boolean irregular = !metrics.straight() && (metrics.turns() > settings.turningLimit()
                || metrics.branches() > settings.branchingLimit() || metrics.yShifts() > settings.yShiftLimit());
        if (!irregular) {
            score = Math.max(0, score - 1);
            return;
        }
        boolean preTargeted = reveal.follows(enclosedStart);
        score += preTargeted ? 2 : crossesNaturalCave(metrics) ? 0.5 : 1;
        if (score < settings.targets().buffer()) return;
        score = 0;

        double fakeAirRatio = fakeAirRatio(settings.fakeCave(), metrics, now);
        double factor = 100.0 / metrics.blocks();
        flagAndAlert(String.format(Locale.ROOT,
                "world=%s pos=%d/%d/%d ore=%s path=%d turns=%d branches=%d y-shifts=%d per-100=%.1f/%.1f/%.1f pre-targeted=%s%s",
                world, ore.x, ore.y, ore.z, sample.material(), metrics.blocks(), metrics.turns(),
                metrics.branches(), metrics.yShifts(), factor * metrics.turns(), factor * metrics.branches(),
                factor * metrics.yShifts(), preTargeted, fakeAirRatio < 0 ? ""
                        : String.format(Locale.ROOT, " artificial-air=%.2f", fakeAirRatio)));
    }

    private boolean crossesNaturalCave(MiningPath.Metrics metrics) {
        int natural = 0;
        for (Vector3i position : metrics.connected()) {
            MiningSample.AirSample air = excavated.get(position);
            if (air != null && air.naturalOpening()) natural++;
        }
        return natural >= 3 && natural * 2 >= metrics.blocks();
    }

    private double fakeAirRatio(XRaySettings.FakeCave settings, MiningPath.Metrics metrics, long now) {
        if (!settings.enabled() || metrics.blocks() < settings.minBlocks()) return -1;
        if (fakeCaveTriggers != 0 && now - fakeCaveStarted >= settings.resetNanos()) fakeCaveTriggers = 0;
        if (fakeCaveTriggers >= settings.maxTriggers()) return -1;
        int sampled = 0;
        int artificial = 0;
        int total = 0;
        for (var entry : excavated.entrySet()) {
            MiningSample.AirSample sample = entry.getValue();
            if (sample == null || sample.sampledCells() == 0 || !metrics.connected().contains(entry.getKey())) continue;
            artificial += sample.artificial();
            total += sample.sampledCells();
            if (++sampled >= settings.sampleLimit()) break;
        }
        if (total == 0) return -1;
        double ratio = (double) artificial / total;
        if (ratio < settings.airRatio()) return -1;
        if (fakeCaveTriggers++ == 0) fakeCaveStarted = now;
        return ratio;
    }

    void interruptPath() {
        excavated.clear();
        previousOre = null;
    }

    void resetSampling() {
        interruptPath();
        score = 0;
        fakeCaveTriggers = 0;
    }
}
