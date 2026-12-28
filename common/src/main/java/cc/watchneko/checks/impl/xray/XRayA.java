package cc.watchneko.checks.impl.xray;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.util.Vector3i;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@CheckData(name = "XRayA", alternativeName = "XRayD", description = "Repeated targeting of enclosed ore before explosions exposed it", setback = -1)
public final class XRayA extends Check {
    private final Map<Long, Boolean> blasts = new HashMap<>();
    private int samples;
    private long started;
    private double score;

    public XRayA(PlayerData player) {
        super(player);
    }

    void observe(XRaySettings.Blast config, UUID world, Vector3i position, long now, MiningSample sample,
                 @Nullable Long enclosedStart) {
        MiningSample.Ore ore = sample.ore();
        if (!config.targets().includes(sample.material()) || ore == null || ore.discovery() != MiningSample.Discovery.FIRST
                || ore.blastEnvironment() != MiningSample.Environment.ENCLOSED || ore.blast() == null) return;

        if ((samples != 0 || score != 0) && now - started >= config.retentionNanos()) {
            blasts.clear();
            samples = 0;
            score = 0;
        }
        if (samples == 0) started = now;
        samples++;
        if (ore.blast().wasTargetedBeforeBlast(player.uuid, enclosedStart)) {
            blasts.merge(ore.blast().id(), ore.blast().exact(), Boolean::logicalOr);
        }
        if (samples < config.minSamples()) return;

        int hits = blasts.size();
        int totalSamples = samples;
        int exact = -1;
        if (hits >= config.minHits() && (double) hits / totalSamples > config.suspiciousRate()) {
            score += hits * config.penaltyMultiplier();
            if (score >= config.targets().buffer()) {
                exact = (int) blasts.values().stream().filter(Boolean::booleanValue).count();
                score = 0;
            }
        } else {
            score = Math.max(0, score - 1);
        }
        blasts.clear();
        samples = 0;

        if (exact >= 0) {
            flagAndAlert(String.format(Locale.ROOT, "world=%s pos=%d/%d/%d ore=%s hits=%d/%d exact=%d rate=%.3f",
                    world, position.x, position.y, position.z, sample.material(), hits, totalSamples,
                    exact, (double) hits / totalSamples));
        }
    }

    void resetSampling() {
        blasts.clear();
        samples = 0;
        score = 0;
    }
}
