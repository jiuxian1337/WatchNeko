package cc.watchneko.checks.impl.analysis;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;

/**
 * The "component" verdict of {@link AnalysisB}, as a separate check.
 *
 * <p>Upstream punishes this path without adding global VL and with a 3.5 s attack block, so it lives in the
 * {@code NoPenalty} group; the block duration is {@link #mitigateDamageMs}. A separate check gives this
 * path its own punishments entry.
 *
 * <p>It has no listener; {@link AnalysisB} calls it, like {@code Reach} calls {@code Hitboxes}.
 */
@CheckData(
        name = "AnalysisC",
        configName = "AnalysisC",
        description = "basic heuristic component score",
        decay = 0.05
)
public final class AnalysisC extends Check {

    public long mitigateDamageMs = 3500L;

    public AnalysisC(final PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(final ConfigManager config) {
        mitigateDamageMs = Math.max(0L, (long) config.getDoubleElse("AnalysisC.mitigate-damage-ms", mitigateDamageMs));
    }
}
