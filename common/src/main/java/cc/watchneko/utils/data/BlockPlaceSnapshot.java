package cc.watchneko.utils.data;

import cc.watchneko.utils.nmsutil.raycast.Raycast;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3f;
import com.github.retrooper.packetevents.util.Vector3i;

public record BlockPlaceSnapshot(InteractionHand hand, int sequence, boolean sneaking, ItemStack item, boolean emptyHands,
                                 int slot, Raycast.BlockHitResult pick, Click click) {
    public record Click(Vector3i position, BlockFace face, int faceId, Vector3f cursor, boolean inside, int stateId) {}

    public BlockPlaceSnapshot {
        item = item.copy();
    }

    @Override
    public ItemStack item() {
        return item.copy();
    }
}
