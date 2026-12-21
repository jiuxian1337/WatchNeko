package cc.watchneko.checks.impl.breaking;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.BlockBreakCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext.Action;
import cc.watchneko.utils.nmsutil.raycast.RotationRaycast;
import cc.watchneko.utils.nmsutil.raycast.RotationRaycast.Verdict;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;

@CheckData(name = "RotationBreak", experimental = true)
public class RotationBreak extends Check implements BlockBreakCheck {
    private double flagBuffer;

    public RotationBreak(PlayerData player) {
        super(player);
    }

    @Override
    public void onBlockBreak(BlockBreak blockBreak) {
        if (blockBreak.action == DiggingAction.CANCELLED_DIGGING || player.gamemode == GameMode.SPECTATOR
                || player.inVehicle() || !isDetectionEnabled()) return;

        blockBreak.rotation = RotationRaycast.capture(player, Action.BLOCK_BREAK, player.inventory.getHeldItem().getType().getPlacedType(),
                blockBreak.position, blockBreak.face, blockBreak.sequence);
        if (flagBuffer > 0 && blockBreak.rotation.received() == Verdict.DEFINITE_MISS
                && flagAndAlert("pre-flying, action=" + blockBreak.action)) {
            blockBreak.rotation = null;
            if (shouldModifyPackets()) blockBreak.cancel();
        }
    }

    @Override
    public void onPostFlyingBlockBreak(BlockBreak blockBreak) {
        if (blockBreak.rotation == null || player.gamemode == GameMode.SPECTATOR || player.inVehicle() || !isDetectionEnabled()) return;

        Verdict result = blockBreak.rotation.replay(player);
        if (result == Verdict.DEFINITE_MISS) {
            flagBuffer = 1;
            flagAndAlert("post-flying, action=" + blockBreak.action);
        } else if (result == Verdict.DEFINITE_HIT) {
            flagBuffer = Math.max(0, flagBuffer - 0.1);
        }
    }
}
