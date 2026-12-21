package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.utils.math.GrimMath;
import com.github.retrooper.packetevents.util.Vector3d;

public final class BlockTraversal {
    private static final Object STOP = new Object();
    // Provisional owner bounds: X/Z [-.25, 1.25], Y [-.25, 1.5]. Keep UNKNOWN_SHAPE_BOUNDS.
    private static final double MAX_OVERHANG = 0.5;
    private static final int HALO = (int) Math.ceil(MAX_OVERHANG);

    private BlockTraversal() {}

    @FunctionalInterface
    public interface Visitor<T> {
        T visit(int x, int y, int z);
    }

    @FunctionalInterface
    public interface CellVisitor {
        boolean visit(int x, int y, int z);
    }

    @FunctionalInterface
    public interface RankedCellVisitor {
        boolean visit(int x, int y, int z, int rank);
    }

    /** Visits owner cells in compatibility order until the first non-null result. */
    public static <T> T first(Vector3d start, Vector3d end, Visitor<T> visitor) {
        return walk(start, end, (x, y, z, rank) -> visitor.visit(x, y, z));
    }

    /** Visits every owner cell in compatibility order. Return false to stop. */
    public static void visit(Vector3d start, Vector3d end, CellVisitor visitor) {
        visitRanked(start, end, (x, y, z, rank) -> visitor.visit(x, y, z));
    }

    /** Visits every owner cell in compatibility order with its zero-based DDA rank. */
    public static void visitRanked(Vector3d start, Vector3d end, RankedCellVisitor visitor) {
        walk(start, end, (x, y, z, rank) -> visitor.visit(x, y, z, rank) ? null : STOP);
    }

    /** Monotone DDA adds only the leading slab of the halo after each step. */
    public static boolean visitHalo(RaySegment ray, int budget, RankedCellVisitor visitor) {
        class Halo implements IndexedVisitor<Object> {
            int lastX, lastY, lastZ, remaining = budget;

            @Override
            public Object visit(int x, int y, int z, int rank) {
                int dx = rank == 0 ? 0 : x - lastX;
                int dy = rank == 0 ? 0 : y - lastY;
                int dz = rank == 0 ? 0 : z - lastZ;
                lastX = x;
                lastY = y;
                lastZ = z;
                if (rank > 0 && dx == 0 && dy == 0 && dz == 0) return null;
                int maxX = x + (dx < 0 ? -HALO : HALO);
                int maxY = y + (dy < 0 ? -HALO : HALO);
                int maxZ = z + (dz < 0 ? -HALO : HALO);
                for (int i = x + (dx > 0 ? HALO : -HALO); i <= maxX; i++) {
                    for (int j = y + (dy > 0 ? HALO : -HALO); j <= maxY; j++) {
                        for (int k = z + (dz > 0 ? HALO : -HALO); k <= maxZ; k++) {
                            if (remaining-- <= 0 || !visitor.visit(i, j, k, rank)) return STOP;
                        }
                    }
                }
                return null;
            }
        }
        return walk(ray.start(), ray.end(), new Halo()) == null;
    }

    @FunctionalInterface
    private interface IndexedVisitor<T> {
        T visit(int x, int y, int z, int rank);
    }

    private static <T> T walk(Vector3d start, Vector3d end, IndexedVisitor<T> visitor) {
        if (start.equals(end)) return null;

        double endX = GrimMath.lerp(-1.0E-7D, end.x, start.x);
        double endY = GrimMath.lerp(-1.0E-7D, end.y, start.y);
        double endZ = GrimMath.lerp(-1.0E-7D, end.z, start.z);
        double startX = GrimMath.lerp(-1.0E-7D, start.x, end.x);
        double startY = GrimMath.lerp(-1.0E-7D, start.y, end.y);
        double startZ = GrimMath.lerp(-1.0E-7D, start.z, end.z);
        int x = GrimMath.floor(startX);
        int y = GrimMath.floor(startY);
        int z = GrimMath.floor(startZ);
        int rank = 0;
        T result = visitor.visit(x, y, z, rank++);
        if (result != null) return result;

        double xDiff = endX - startX;
        double yDiff = endY - startY;
        double zDiff = endZ - startZ;
        double xSign = Math.signum(xDiff);
        double ySign = Math.signum(yDiff);
        double zSign = Math.signum(zDiff);
        double posXInverse = xSign == 0 ? Double.MAX_VALUE : xSign / xDiff;
        double posYInverse = ySign == 0 ? Double.MAX_VALUE : ySign / yDiff;
        double posZInverse = zSign == 0 ? Double.MAX_VALUE : zSign / zDiff;
        double nextX = posXInverse * (xSign > 0 ? 1.0D - GrimMath.frac(startX) : GrimMath.frac(startX));
        double nextY = posYInverse * (ySign > 0 ? 1.0D - GrimMath.frac(startY) : GrimMath.frac(startY));
        double nextZ = posZInverse * (zSign > 0 ? 1.0D - GrimMath.frac(startZ) : GrimMath.frac(startZ));

        while (nextX <= 1.0D || nextY <= 1.0D || nextZ <= 1.0D) {
            if (nextX < nextY) {
                if (nextX < nextZ) {
                    x += (int) xSign;
                    nextX += posXInverse;
                } else {
                    z += (int) zSign;
                    nextZ += posZInverse;
                }
            } else if (nextY < nextZ) {
                y += (int) ySign;
                nextY += posYInverse;
            } else {
                z += (int) zSign;
                nextZ += posZInverse;
            }
            result = visitor.visit(x, y, z, rank++);
            if (result != null) return result;
        }
        return null;
    }
}
