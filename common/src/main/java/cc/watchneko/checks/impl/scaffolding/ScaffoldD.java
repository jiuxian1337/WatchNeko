package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import com.github.retrooper.packetevents.protocol.world.BlockFace;

@CheckData(
        name = "ScaffoldD",
        configName = "ScaffoldD",
        decay = 0.86,
        description = ""
)
public final class ScaffoldD extends ScaffoldCheck {

    public ScaffoldD(PlayerData player) {
        super(player);
    }

    @Override
    public void onBlockPlace(final BlockPlace place) {
        if (!isDetectionEnabled() || place.isCancelled() || !place.isBlock || !place.hasPlacementPosition()
                || place.replaceClicked || place.position.y >= player.y) return;

        if (!continuesBridge(place, WatchNekoAPI.INSTANCE.getTickManager().currentTick)) buffer = 0;
        final BlockFace face = place.getFace();
        final var input = getInferredInput(player);
        if (input != null && input.getX() == 0 && input.getZ() < 0 && outsideDiagonal(player.xRot)
                && face != BlockFace.UP && face != BlockFace.DOWN) {
            if (!player.isSneaking && !player.isJumping && player.onGround) {
                buffer++;
            } else {
                buffer = Math.max(0, buffer - 0.25F);
            }
        } else {
            buffer = Math.max(0, buffer - 1F);
        }

        if (buffer > 5 && flagAndAlert("pitch=" + player.yRot + "\nyaw=" + player.xRot)) {
            if (shouldCancel()) {
                cancel();
                player.mitigateDamage();
                place.resync();
            }
            buffer = 1;
        }
    }

    static boolean outsideDiagonal(float yaw) {
        float quadrant = ((yaw % 90) + 90) % 90;
        return Math.abs(quadrant - 45) > 22.5F;
    }
}
