package cc.watchneko.checks.impl.analysis;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;

/**
 * The IQR verdict of {@link AnalysisJ}, as a separate check with its own punishments entry.
 *
 * <p>Upstream adds VL for this path but blocks attacks for 0 ms, so the mitigation window defaults to
 * nothing.
 */
@CheckData(
        name = "AnalysisK",
        configName = "AnalysisK",
        description = "statistics IQR verdict",
        decay = 0.05
)
public final class AnalysisK extends Check {

    public long mitigateDamageMs;

    public AnalysisK(final PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(final ConfigManager config) {
        mitigateDamageMs = Math.max(0L, (long) config.getDoubleElse("AnalysisK.mitigate-damage-ms", mitigateDamageMs));
    }
}
