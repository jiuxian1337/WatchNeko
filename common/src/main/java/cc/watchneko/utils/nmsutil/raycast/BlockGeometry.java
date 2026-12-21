package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.nmsutil.ReachUtils;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;

public record BlockGeometry(boolean known, boolean far, boolean hidden) {
    public static final BlockGeometry UNKNOWN = new BlockGeometry(false, false, false);

    public static BlockGeometry evaluate(Vector3d origin, double[] heights, double threshold, boolean uncertain,
                                         Vector3i pos, BlockFace face, SimpleCollisionBox[] boxes, int count,
                                         double range, boolean digging) {
        if (heights.length == 0) return UNKNOWN;
        double min = heights[0], max = heights[0];
        for (double h : heights) {
            min = Math.min(min, h);
            max = Math.max(max, h);
        }
        var eyes = new SimpleCollisionBox(origin.x, origin.y + min, origin.z, origin.x, origin.y + max, origin.z);
        if (uncertain) eyes.expand(threshold);
        var bounds = new SimpleCollisionBox(pos);
        boolean hidden = face != null && count > 0;
        for (int i = 0; i < count; i++) {
            var box = boxes[i];
            bounds.encompass(box);
            if (hidden && (eyes.isCollided(box) || !behind(eyes, box, face))) hidden = false;
        }
        // Preserve the original range allowance without adding movement uncertainty twice.
        double allowance = threshold * Math.sqrt(digging ? 3 : 2);
        boolean far = ReachUtils.getMinReachToBox(origin, heights, bounds) > range + allowance;
        if (far && uncertain) {
            bounds.expand(threshold);
            far = ReachUtils.getMinReachToBox(origin, heights, bounds) > range;
        }
        return new BlockGeometry(true, far, hidden);
    }

    private static boolean behind(SimpleCollisionBox eyes, SimpleCollisionBox box, BlockFace face) {
        return switch (face) {
            case NORTH -> eyes.minZ > box.minZ;
            case SOUTH -> eyes.maxZ < box.maxZ;
            case EAST -> eyes.maxX < box.maxX;
            case WEST -> eyes.minX > box.minX;
            case UP -> eyes.maxY < box.maxY;
            case DOWN -> eyes.minY > box.minY;
            default -> false;
        };
    }
}
