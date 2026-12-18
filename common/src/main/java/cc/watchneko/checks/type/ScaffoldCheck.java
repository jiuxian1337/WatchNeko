package cc.watchneko.checks.type;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.impl.scaffolding.ScaffoldProcessor;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import com.github.retrooper.packetevents.util.Vector3i;

public class ScaffoldCheck extends BlockPlaceCheck {
    private long cancelForMs;
    private Vector3i previousPlacement;
    private int previousPlacementTick;
    private long previousPlacementTeleport;

    public ScaffoldCheck(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        super.onReload(config);
        this.cancelForMs = config.getLongElse(getConfigName() + ".cancel-for-ms", 500L);
        previousPlacement = null;
    }

    @Override
    protected boolean shouldCancel() {
        return shouldModifyPackets() && super.shouldCancel();
    }

    protected void cancel() {
        if (cancelForMs > 0L && shouldCancel()) {
            player.checkManager.getBlockPlaceCheck(ScaffoldProcessor.class).cancelPlacements(this, cancelForMs);
        }
    }

    protected boolean continuesBridge(BlockPlace place, int tick) {
        final Vector3i placed = place.getPlacedBlockPos();
        final boolean adjacent = previousPlacement != null && placed.y == previousPlacement.y
                && Math.abs(placed.x - previousPlacement.x) + Math.abs(placed.z - previousPlacement.z) == 1;
        final boolean continuous = previousPlacement != null && (previousPlacement.equals(place.position) || adjacent)
                && tick - previousPlacementTick <= 20 && previousPlacementTeleport == player.lastServerTeleport;
        previousPlacement = placed;
        previousPlacementTick = tick;
        previousPlacementTeleport = player.lastServerTeleport;
        return continuous;
    }
}
