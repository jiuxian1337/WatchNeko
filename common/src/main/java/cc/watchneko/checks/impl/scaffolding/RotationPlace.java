package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.BlockPlaceCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext.Action;
import cc.watchneko.utils.nmsutil.raycast.RotationRaycast;
import cc.watchneko.utils.nmsutil.raycast.RotationRaycast.Verdict;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;

@CheckData(name = "RotationPlace", description = "Placed a block while not looking at it")
public class RotationPlace extends BlockPlaceCheck {
    private double flagBuffer;

    public RotationPlace(PlayerData player) {
        super(player);
    }

    @Override
    public void onBlockPlace(BlockPlace place) {
        if (place.material == StateTypes.SCAFFOLDING || player.gamemode == GameMode.SPECTATOR
                || player.inVehicle() || !isDetectionEnabled()) return;

        place.rotation = RotationRaycast.capture(player, Action.BLOCK_PLACE, place.itemStack.getType().getPlacedType(),
                place.position, place.getFace(), place.sequence);
        if (flagBuffer > 0 && place.rotation.received() == Verdict.DEFINITE_MISS && flagAndAlert("pre-flying")) {
            place.rotation = null;
            if (shouldModifyPackets() && shouldCancel()) place.resync();
        }
    }

    @Override
    public void onPostFlyingBlockPlace(BlockPlace place) {
        if (place.rotation == null || player.gamemode == GameMode.SPECTATOR || player.inVehicle() || !isDetectionEnabled()) return;

        Verdict result = place.rotation.replay(player);
        if (result == Verdict.DEFINITE_MISS) {
            flagBuffer = 1;
            flagAndAlert("post-flying");
        } else if (result == Verdict.DEFINITE_HIT) {
            flagBuffer = Math.max(0, flagBuffer - 0.1);
        }
    }
}
