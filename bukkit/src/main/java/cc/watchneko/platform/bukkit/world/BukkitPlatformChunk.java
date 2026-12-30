package cc.watchneko.platform.bukkit.world;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.platform.api.Platform;
import cc.watchneko.platform.api.world.PlatformChunk;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class BukkitPlatformChunk implements PlatformChunk {
    private static final int MAX_CACHED_STATES = 16384;
    private static final Map<BlockData, Integer> blockDataToId = WatchNekoAPI.INSTANCE.getPlatform() == Platform.FOLIA ? new ConcurrentHashMap<>() : new HashMap<>();
    private static final boolean isFlat = PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_13);
    private final Chunk chunk;

    public BukkitPlatformChunk(@NotNull Chunk chunk) {
        this.chunk = chunk;
    }

    @Override
    public int getBlockID(int x, int y, int z) {
        Block block = chunk.getBlock(x, y, z);
        if (!isFlat) {
            return (block.getType().getId() << 4) | block.getData();
        }
        BlockData blockData = block.getBlockData();
        Integer cached = blockDataToId.get(blockData);
        if (cached != null) {
            return cached;
        }
        WrappedBlockState state = WrappedBlockState.getByString(
                PacketEvents.getAPI().getServerManager().getVersion().toClientVersion(),
                blockData.getAsString(false)
        );
        int id = state.getGlobalId();
        if (state.getType() == StateTypes.AIR && !isAirMaterial(blockData.getMaterial())) {
            return id;
        }
        if (blockDataToId.size() >= MAX_CACHED_STATES) {
            blockDataToId.clear();
        }
        blockDataToId.put(blockData, id);
        return id;
    }

    private static boolean isAirMaterial(Material material) {
        String name = material.name();
        return name.equals("AIR") || name.equals("CAVE_AIR") || name.equals("VOID_AIR");
    }
}
