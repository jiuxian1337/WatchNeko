package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.utils.collisions.datatypes.CollisionBox;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.math.Vector3dm;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3d;

import java.util.ArrayList;

public record RaySegment(Vector3d start, Vector3d end) {
    private static final double PARALLEL_SQUARED = 1.0000000116860974E-7;

    public RaySegment {
        start = copy(start);
        end = copy(end);
    }

    public static RaySegment from(Vector3dm eye, Vector3dm look, double range) {
        double x = eye.getX(), y = eye.getY(), z = eye.getZ();
        return new RaySegment(new Vector3d(x, y, z), new Vector3d(
                x + look.getX() * range, y + look.getY() * range, z + look.getZ() * range));
    }

    public boolean startsInside(SimpleCollisionBox box) {
        return start.x > box.minX && start.x < box.maxX && start.y > box.minY && start.y < box.maxY
                && start.z > box.minZ && start.z < box.maxZ;
    }

    @Override
    public Vector3d start() {
        return copy(start);
    }

    @Override
    public Vector3d end() {
        return copy(end);
    }

    private static Vector3d copy(Vector3d vector) {
        return new Vector3d(vector.x, vector.y, vector.z);
    }

    public record Hit(double t, Vector3d point, BlockFace face, int faces) {
        public Hit {
            point = copy(point);
        }

        @Override
        public Vector3d point() {
            return copy(point);
        }

        public boolean includes(BlockFace side) {
            return (faces & (1 << side.ordinal())) != 0;
        }
    }

    /** Reusable within one query. A hit never retains a reference to a shape. */
    public static final class Scratch {
        private final ArrayList<SimpleCollisionBox> boxes = new ArrayList<>(4);
        private double distance, t, x, y, z;
        private BlockFace face;
        private int faces;

        public Hit intersect(RaySegment ray, CollisionBox shape) {
            intersectDistanceSquared(ray, shape);
            return face == null ? null : new Hit(t, new Vector3d(x, y, z), face, faces);
        }

        public double intersectDistanceSquared(RaySegment ray, CollisionBox shape) {
            distance = Double.POSITIVE_INFINITY;
            face = null;
            if (shape instanceof SimpleCollisionBox box) {
                clip(ray, box);
            } else {
                boxes.clear();
                shape.downCast(boxes);
                for (int i = 0; i < boxes.size(); i++) clip(ray, boxes.get(i));
            }
            return distance;
        }

        private void clip(RaySegment ray, SimpleCollisionBox box) {
            Vector3d a = ray.start;
            double dx = ray.end.x - a.x, dy = ray.end.y - a.y, dz = ray.end.z - a.z;
            if (dx * dx >= PARALLEL_SQUARED) {
                plane(a, dx, dy, dz, (box.minX - a.x) / dx, box, BlockFace.WEST);
                plane(a, dx, dy, dz, (box.maxX - a.x) / dx, box, BlockFace.EAST);
            }
            if (dy * dy >= PARALLEL_SQUARED) {
                plane(a, dx, dy, dz, (box.minY - a.y) / dy, box, BlockFace.DOWN);
                plane(a, dx, dy, dz, (box.maxY - a.y) / dy, box, BlockFace.UP);
            }
            if (dz * dz >= PARALLEL_SQUARED) {
                plane(a, dx, dy, dz, (box.minZ - a.z) / dz, box, BlockFace.NORTH);
                plane(a, dx, dy, dz, (box.maxZ - a.z) / dz, box, BlockFace.SOUTH);
            }
        }

        private void plane(Vector3d a, double dx, double dy, double dz, double u, SimpleCollisionBox box, BlockFace side) {
            if (!(u >= 0 && u <= 1)) return;
            double px = a.x + dx * u, py = a.y + dy * u, pz = a.z + dz * u;
            if (side.getModX() == 0 && (px < box.minX || px > box.maxX)
                    || side.getModY() == 0 && (py < box.minY || py > box.maxY)
                    || side.getModZ() == 0 && (pz < box.minZ || pz > box.maxZ)) return;

            // Preserve rounded distance and first-plane ordering for the legacy adapter.
            double d = GrimMath.square(a.x - px) + GrimMath.square(a.y - py) + GrimMath.square(a.z - pz);
            if (d < distance) {
                distance = d;
                t = u;
                x = px;
                y = py;
                z = pz;
                face = side;
                faces = 1 << side.ordinal();
            } else if (d == distance) {
                faces |= 1 << side.ordinal();
            }
        }
    }
}
