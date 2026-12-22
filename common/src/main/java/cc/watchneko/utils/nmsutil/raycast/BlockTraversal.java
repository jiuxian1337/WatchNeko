package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.utils.math.GrimMath;
import com.github.retrooper.packetevents.util.Vector3d;

public final class BlockTraversal {
    private static final Object STOP = new Object();
    // Include the largest current dynamic owner overhang (walls reach 1.5 blocks high).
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

    /** Returns whether traversal reached the end without being stopped by the visitor. */
    public static boolean visitRanked(Vector3d start, Vector3d end, RankedCellVisitor visitor) {
        return walk(start, end, (x, y, z, rank) -> visitor.visit(x, y, z, rank) ? null : STOP) == null;
    }

    @FunctionalInterface
    interface LegacyCellVisitor {
        boolean visit(int x, int y, int z, int rank, Vector3d entry);
    }

    /** Java 1.8 checks shapes from each cell's entry point, including the cell containing the end. */
    static boolean visitLegacy(RaySegment ray, LegacyCellVisitor visitor) {
        Vector3d entry = ray.start();
        Vector3d end = ray.end();
        int x = GrimMath.floor(entry.x), y = GrimMath.floor(entry.y), z = GrimMath.floor(entry.z);
        int endX = GrimMath.floor(end.x), endY = GrimMath.floor(end.y), endZ = GrimMath.floor(end.z);
        if (!visitor.visit(x, y, z, 0, entry)) return true;
        for (int rank = 1; rank <= 201; rank++) {
            if (x == endX && y == endY && z == endZ) return true;
            double edgeX = endX > x ? x + 1.0 : x;
            double edgeY = endY > y ? y + 1.0 : y;
            double edgeZ = endZ > z ? z + 1.0 : z;
            double dx = end.x - entry.x, dy = end.y - entry.y, dz = end.z - entry.z;
            double tx = x == endX ? 999 : legacyFraction(edgeX - entry.x, dx);
            double ty = y == endY ? 999 : legacyFraction(edgeY - entry.y, dy);
            double tz = z == endZ ? 999 : legacyFraction(edgeZ - entry.z, dz);
            if (tx < ty && tx < tz) {
                entry = new Vector3d(edgeX, entry.y + dy * tx, entry.z + dz * tx);
                x = GrimMath.floor(edgeX) - (endX < x ? 1 : 0);
                y = GrimMath.floor(entry.y);
                z = GrimMath.floor(entry.z);
            } else if (ty < tz) {
                entry = new Vector3d(entry.x + dx * ty, edgeY, entry.z + dz * ty);
                x = GrimMath.floor(entry.x);
                y = GrimMath.floor(edgeY) - (endY < y ? 1 : 0);
                z = GrimMath.floor(entry.z);
            } else {
                entry = new Vector3d(entry.x + dx * tz, entry.y + dy * tz, edgeZ);
                x = GrimMath.floor(entry.x);
                y = GrimMath.floor(entry.y);
                z = GrimMath.floor(edgeZ) - (endZ < z ? 1 : 0);
            }
            if (!visitor.visit(x, y, z, rank, entry)) return true;
        }
        return false;
    }

    private static double legacyFraction(double distance, double delta) {
        double t = distance / delta;
        return t == 0 ? -1.0e-4 : t;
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

    static boolean visitPotentialOwners(RaySegment ray, double allowance, int budget, RankedCellVisitor visitor) {
        return visitPaddedCells(ray, MAX_OVERHANG + allowance, budget, visitor);
    }

    static boolean visitPaddedCells(RaySegment ray, double padding, int budget, RankedCellVisitor visitor) {
        return visitHalo(ray, budget, (x, y, z, rank) -> !ray.crossesBounds(x - padding, y - padding, z - padding,
                x + 1 + padding, y + 1 + padding, z + 1 + padding) || visitor.visit(x, y, z, rank));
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
