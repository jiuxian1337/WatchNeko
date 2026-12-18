package cc.watchneko.checks.impl.breaking;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.BlockBreakCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;

@CheckData(name = "PositionBreakB", experimental = true)
public class PositionBreakB extends Check implements BlockBreakCheck {
    private final int releaseFace = player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_8) ? 0 : 255;
    private BlockBreak pendingSwitch;

    public PositionBreakB(PlayerData player) {
        super(player);
    }

    @Override
    public void onBlockBreak(BlockBreak blockBreak) {
        BlockBreak aborted = pendingSwitch;
        pendingSwitch = null;
        if (blockBreak.isCancelled()) return;
        if (blockBreak.action == DiggingAction.START_DIGGING && aborted != null
                && !aborted.position.equals(blockBreak.position) && aborted.face != blockBreak.face
                && player.isTickingReliablyFor(3)) {
            flagAndAlert("abortFace=" + aborted.face + ", startFace=" + blockBreak.face);
        }

        if (blockBreak.action == DiggingAction.CANCELLED_DIGGING && blockBreak.faceId != releaseFace) {
            pendingSwitch = blockBreak;
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (isTickPacket(event.getPacketType()) || player.packetStateData.lastPacketWasTeleport) {
            pendingSwitch = null;
        }
    }
}
