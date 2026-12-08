package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.analysis.aim.trajectory.Rotation;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import com.github.retrooper.packetevents.protocol.world.BlockFace;

import java.util.ArrayList;
import java.util.List;


@CheckData(
        name = "ScaffoldG",
        description = "jitter scaffold analysis"
)
public final class ScaffoldG extends ScaffoldCheck {

    public ScaffoldG(PlayerData player) {
        super(player);
    }

    private long lastPlace;
    private final List<Rotation> rotations = new ArrayList<>();

    @Override
    public void onBlockPlace(BlockPlace place) {
        if (!isDetectionEnabled() || place.isCancelled() || !place.isBlock || place.replaceClicked || place.position.y >= player.y) {
            return;
        }

        final BlockFace face = place.getFace();
        if (face == BlockFace.OTHER) return;

        lastPlace = System.currentTimeMillis();
    }

    @Override
    public void process(RotationUpdate rotationUpdate) {
        if (System.currentTimeMillis() - lastPlace >= 2000L) return;

        float absDYaws = 0, absDPitchs = 0;
        if (rotations.size() >= 20) {
            Rotation lastRotation = rotations.get(0);
            for (Rotation rotation : rotations) {
                float dYaw = Rotation.getAngleDifference(rotation.getYaw(), lastRotation.getYaw());
                float dPitch = Rotation.getAngleDifference(rotation.getPitch(), lastRotation.getPitch());
                float absDYaw = Math.abs(dYaw);
                float absDPitch = Math.abs(dPitch);
//                if (absDYaw >= 90 || absDPitch >= 45) break;
                absDYaws += absDYaw;
                absDPitchs += absDPitch;

                lastRotation = rotation;
            }
            float dYaw = Rotation.getAngleDifference(rotations.get(0).getYaw(), rotations.get(rotations.size() - 1).getYaw());
            float dPitch = Rotation.getAngleDifference(rotations.get(0).getPitch(), rotations.get(rotations.size() - 1).getPitch());

            alert("ady=" + absDYaws + ", adp=" + absDPitchs + "\ndy=" + dYaw + ", dp=" + dPitch);

            rotations.clear();
        }

        rotations.add(new Rotation(rotationUpdate.getTo().getYaw(), rotationUpdate.getTo().getPitch()));

    }
}
