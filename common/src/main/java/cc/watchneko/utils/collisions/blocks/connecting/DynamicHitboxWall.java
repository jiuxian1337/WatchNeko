package cc.watchneko.utils.collisions.blocks.connecting;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.collisions.CollisionData;
import cc.watchneko.utils.collisions.datatypes.*;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.defaulttags.BlockTags;
import com.github.retrooper.packetevents.protocol.world.states.enums.East;
import com.github.retrooper.packetevents.protocol.world.states.enums.North;
import com.github.retrooper.packetevents.protocol.world.states.enums.South;
import com.github.retrooper.packetevents.protocol.world.states.enums.West;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;

public class DynamicHitboxWall extends DynamicConnecting implements HitBoxFactory {
    @Override
    public CollisionBox fetch(PlayerData player, StateType heldItem, ClientVersion version, WrappedBlockState state, boolean isTargetBlock, int x, int y, int z) {
        int[] connections = getConnections(player, version, state, x, y, z);
        int north = connections[0], south = connections[1], west = connections[2], east = connections[3], up = connections[4];

        if (version.isNewerThanOrEquals(ClientVersion.V_1_13)) {
            return getModernHitBox(north, south, west, east, up);
        } else {
            return getLegacyHitBox(north != 0, south != 0, west != 0, east != 0);
        }
    }

    private int[] getConnections(PlayerData player, ClientVersion version, WrappedBlockState state, int x, int y, int z) {
        int north, south, west, east, up;

        if (isModernServer()) {
            north = getConnectionValue(state.getNorth());
            east = getConnectionValue(state.getEast());
            south = getConnectionValue(state.getSouth());
            west = getConnectionValue(state.getWest());
            up = state.isUp() ? 1 : 0;
        } else {
            north = connectsTo(player, version, x, y, z, BlockFace.NORTH) ? 1 : 0;
            south = connectsTo(player, version, x, y, z, BlockFace.SOUTH) ? 1 : 0;
            west = connectsTo(player, version, x, y, z, BlockFace.WEST) ? 1 : 0;
            east = connectsTo(player, version, x, y, z, BlockFace.EAST) ? 1 : 0;
            up = 1;
        }

        return new int[]{north, south, west, east, up};
    }

    private boolean isModernServer() {
        return PacketEvents.getAPI().getServerManager().getVersion().isNewerThan(ServerVersion.V_1_12_2);
    }

    private int getConnectionValue(Enum<?> direction) {
        if (direction == North.NONE || direction == East.NONE || direction == South.NONE || direction == West.NONE
                || direction == North.FALSE || direction == East.FALSE || direction == South.FALSE || direction == West.FALSE) {
            return 0;
        }
        return direction == North.TALL || direction == East.TALL || direction == South.TALL || direction == West.TALL ? 2 : 1;
    }

    private CollisionBox getModernHitBox(int north, int south, int west, int east, int up) {
        ComplexCollisionBox box = new ComplexCollisionBox(5);
        if (up == 1) {
            box.add(new HexCollisionBox(4, 0, 4, 12, 16, 12));
        }

        addDirectionalBox(box, north, 5, 0, 0.0D, 11, 14, 11);
        addDirectionalBox(box, south, 5, 0, 5, 11, 14, 16);
        addDirectionalBox(box, west, 0, 0, 5, 11, 14, 11);
        addDirectionalBox(box, east, 5, 0, 5, 16, 14, 11);

        return box;
    }

    private void addDirectionalBox(ComplexCollisionBox box, int direction, double x1, double y1, double z1, double x2, double y2, double z2) {
        if (direction == 1) {
            box.add(new HexCollisionBox(x1, y1, z1, x2, y2, z2));
        } else if (direction == 2) {
            box.add(new HexCollisionBox(x1, y1, z1, x2, 16, z2));
        }
    }

    private CollisionBox getLegacyHitBox(boolean north, boolean south, boolean west, boolean east) {
        float minX = 0.25F, maxX = 0.75F, minZ = 0.25F, maxZ = 0.75F;
        float maxY = 1.0F;

        if (north) minZ = 0.0F;
        if (south) maxZ = 1.0F;
        if (west) minX = 0.0F;
        if (east) maxX = 1.0F;

        if (north && south && !west && !east) {
            maxY = 0.8125F;
            minX = 0.3125F;
            maxX = 0.6875F;
        } else if (west && east && !north && !south) {
            maxY = 0.8125F;
            minZ = 0.3125F;
            maxZ = 0.6875F;
        }

        return new SimpleCollisionBox(minX, 0.0F, minZ, maxX, maxY, maxZ);
    }

    @Override
    public boolean checkCanConnect(PlayerData player, WrappedBlockState state, StateType one, StateType two, BlockFace direction) {
        return BlockTags.WALLS.contains(one) ||
                CollisionData.getData(one).getMovementCollisionBox(player, player.getClientVersion(), state, 0, 0, 0).isSideFullBlock(direction);
    }
}
