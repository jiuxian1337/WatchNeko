package cc.watchneko.checks.impl.combat;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PostPredictionCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.MessageUtil;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;

@CheckData(name = "MultiInteractB", description = "Sent multiple entity interaction packets with different hit positions in one tick", experimental = true)
public class MultiInteractB extends Check implements PostPredictionCheck {
    private final ArrayList<String> flags = new ArrayList<>();
    private @Nullable Vector3d lastPos;

    public MultiInteractB(final PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!event.isCancelled() && event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            WrapperPlayClientInteractEntity packet = new WrapperPlayClientInteractEntity(event);
            // Only INTERACT_AT carries a hit position; plain INTERACT and ATTACK do not.
            if (packet.getAction() != WrapperPlayClientInteractEntity.InteractAction.INTERACT_AT) return;

            Vector3d pos = packet.getLocation();
            if (pos == null) return;

            if (lastPos != null && !pos.equals(lastPos)) {
                String verbose = "pos=" + MessageUtil.toUnlabledString(pos)
                        + ", lastPos=" + MessageUtil.toUnlabledString(lastPos);
                if (!player.canSkipTicks()) {
                    if (flagAndAlert(verbose) && shouldModifyPackets()) {
                        event.setCancelled(true);
                        player.onPacketCancel();
                    }
                } else {
                    flags.add(verbose);
                }
            }

            lastPos = pos;
        }

        if (!player.cameraEntity.isSelf() || isTickPacket(event.getPacketType())) {
            lastPos = null;
        }
    }

    @Override
    public void onPredictionComplete(PredictionComplete predictionComplete) {
        if (!player.canSkipTicks()) return;

        if (player.isTickingReliablyFor(3)) {
            for (String verbose : flags) {
                flagAndAlert(verbose);
            }
        }

        flags.clear();
    }
}
