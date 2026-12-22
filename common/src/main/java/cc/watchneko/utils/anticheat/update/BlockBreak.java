package cc.watchneko.utils.anticheat.update;

import cc.watchneko.utils.nmsutil.raycast.Raycast;
import cc.watchneko.utils.nmsutil.raycast.RaycastDecision;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.util.Vector3i;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;

public final class BlockBreak {
    public final Vector3i position;
    public final BlockFace face;
    public final int faceId;
    public final DiggingAction action;
    public final int sequence;
    public final @Nullable WrappedBlockState block;
    @Getter
    private boolean cancelled;
    public Raycast.BlockEvidence raycastEvidence;
    public RaycastDecision raycastReplay;
    public boolean instantPrediction;

    public BlockBreak(Vector3i position, BlockFace face, int faceId, DiggingAction action, int sequence, @Nullable WrappedBlockState block) {
        this.position = position;
        this.face = face;
        this.faceId = faceId;
        this.action = action;
        this.sequence = sequence;
        this.block = block;
    }

    public void cancel() {
        this.cancelled = true;
    }
}
