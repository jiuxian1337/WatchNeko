package cc.watchneko.utils.data;

import cc.watchneko.utils.nmsutil.raycast.RotationRaycast;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;

public record BlockPlaceSnapshot(PacketWrapper<?> wrapper, boolean sneaking, RotationRaycast rotation) {
    public BlockPlaceSnapshot(PacketWrapper<?> wrapper, boolean sneaking) {
        this(wrapper, sneaking, null);
    }
}
