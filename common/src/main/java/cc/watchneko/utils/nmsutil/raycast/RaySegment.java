package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.utils.collisions.datatypes.CollisionBox;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.math.Vector3dm;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayList;

public record RaySegment(Vector3d start, Vector3d end) {
    private static final double PARALLEL_SQUARED = 1.0000000116860974E-7;

    public static RaySegment from(Vector3dm eye, Vector3dm look, double range) {
        double x = eye.getX(), y = eye.getY(), z = eye.getZ();
        return new RaySegment(new Vector3d(x, y, z), new Vector3d(
                x + look.getX() * range, y + look.getY() * range, z + look.getZ() * range));
    }

    public boolean startsInside(SimpleCollisionBox box) {
        return inside(start, box);
    }

    boolean startsInside(SimpleCollisionBox box, boolean modern) {
        return modern ? insideModern(start, box) : startsInside(box);
    }

    private static boolean inside(Vector3d point, SimpleCollisionBox box) {
        return point.x > box.minX && point.x < box.maxX && point.y > box.minY && point.y < box.maxY
                && point.z > box.minZ && point.z < box.maxZ;
    }

    private static boolean insideModern(Vector3d point, SimpleCollisionBox box) {
        return point.x >= box.minX && point.x < box.maxX && point.y >= box.minY && point.y < box.maxY
                && point.z >= box.minZ && point.z < box.maxZ;
    }

    public Vector3d pointAt(double t) {
        return start.add((end.x - start.x) * t, (end.y - start.y) * t, (end.z - start.z) * t);
    }

    public double length() {
        return start.distance(end);
    }

    boolean crossesBounds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        return Double.isFinite(entry(minX, minY, minZ, maxX, maxY, maxZ));
    }

    double entry(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        double near = 0, far = 1;
        double dx = end.x - start.x, dy = end.y - start.y, dz = end.z - start.z;
        if (dx == 0) {
            if (start.x < minX || start.x > maxX) return Double.POSITIVE_INFINITY;
        } else {
            near = Math.max(near, ((dx > 0 ? minX : maxX) - start.x) / dx);
            far = Math.min(far, ((dx > 0 ? maxX : minX) - start.x) / dx);
        }
        if (dy == 0) {
            if (start.y < minY || start.y > maxY) return Double.POSITIVE_INFINITY;
        } else {
            near = Math.max(near, ((dy > 0 ? minY : maxY) - start.y) / dy);
            far = Math.min(far, ((dy > 0 ? maxY : minY) - start.y) / dy);
        }
        if (dz == 0) {
            if (start.z < minZ || start.z > maxZ) return Double.POSITIVE_INFINITY;
        } else {
            near = Math.max(near, ((dz > 0 ? minZ : maxZ) - start.z) / dz);
            far = Math.min(far, ((dz > 0 ? maxZ : minZ) - start.z) / dz);
        }
        return near <= far ? near : Double.POSITIVE_INFINITY;
    }

    double stableEntryEnd(SimpleCollisionBox box, double padding) {
        double x = sameFaceEntryEnd(box, end.x > start.x ? BlockFace.WEST : BlockFace.EAST, padding);
        if (Double.isFinite(x)) return x;
        double y = sameFaceEntryEnd(box, end.y > start.y ? BlockFace.DOWN : BlockFace.UP, padding);
        if (Double.isFinite(y)) return y;
        return sameFaceEntryEnd(box, end.z > start.z ? BlockFace.NORTH : BlockFace.SOUTH, padding);
    }

    /** Upper bound on the entry time if every origin in a translated box enters the same face. */
    double sameFaceEntryEnd(SimpleCollisionBox box, BlockFace face, double padding) {
        double dx = end.x - start.x, dy = end.y - start.y, dz = end.z - start.z;
        double vx = face.getModX(), vy = face.getModY(), vz = face.getModZ();
        double speed = -(dx * vx + dy * vy + dz * vz);
        if (speed <= 1e-7) return Double.POSITIVE_INFINITY;
        double distance = switch (face) {
            case WEST -> box.minX - start.x;
            case EAST -> start.x - box.maxX;
            case DOWN -> box.minY - start.y;
            case UP -> start.y - box.maxY;
            case NORTH -> box.minZ - start.z;
            case SOUTH -> start.z - box.maxZ;
            default -> Double.POSITIVE_INFINITY;
        };
        double t = distance / speed, dt = padding / speed;
        // Exclude the inside probe and intersections on the segment endpoints.
        if (t - dt <= .001 || t + dt >= 1) return Double.POSITIVE_INFINITY;
        var point = pointAt(t);
        // On the two transverse axes the crossing point varies by origin offset plus direction * dt.
        if (vx == 0 && !strictlyInside(point.x, box.minX, box.maxX, padding + Math.abs(dx) * dt)
                || vy == 0 && !strictlyInside(point.y, box.minY, box.maxY, padding + Math.abs(dy) * dt)
                || vz == 0 && !strictlyInside(point.z, box.minZ, box.maxZ, padding + Math.abs(dz) * dt)) {
            return Double.POSITIVE_INFINITY;
        }
        return t + dt;
    }

    private static boolean strictlyInside(double coordinate, double min, double max, double padding) {
        return coordinate > min + padding && coordinate < max - padding;
    }

    public record Hit(double t, Vector3d point, BlockFace face, int faces) {
        public boolean includes(BlockFace side) {
            return (faces & (1 << side.ordinal())) != 0;
        }
    }

    /** Reusable within one query. A hit never retains a reference to a shape. */
    public static final class Scratch {
        private static final double MODERN_EPSILON = 1e-7;
        private static final double FACE_TIE = 1e-9;
        private final ArrayList<SimpleCollisionBox> boxes = new ArrayList<>(4);
        private final boolean modern;
        private double distance, t, x, y, z;
        private BlockFace face;
        private int faces;
        private int clips;

        public Scratch() {
            this(false);
        }

        Scratch(boolean modern) {
            this.modern = modern;
        }

        int clips() {
            return clips;
        }

        boolean contains(Vector3d point, CollisionBox shape) {
            if (shape instanceof SimpleCollisionBox box) return insideShape(point, box);
            boxes.clear();
            shape.downCast(boxes);
            for (int i = 0; i < boxes.size(); i++) if (insideShape(point, boxes.get(i))) return true;
            return false;
        }

        boolean containsStart(RaySegment ray, SimpleCollisionBox box) {
            return ray.startsInside(box, modern);
        }

        private boolean insideShape(Vector3d point, SimpleCollisionBox box) {
            return modern ? insideModern(point, box) : inside(point, box);
        }

        public Hit intersect(RaySegment ray, CollisionBox shape) {
            intersectDistanceSquared(ray, shape);
            return face == null ? null : new Hit(t, new Vector3d(x, y, z), face, faces);
        }

        Hit intersectLegacyBlock(RaySegment ray, CollisionBox shape, Vector3i owner) {
            var offset = new Vector3d(owner.x, owner.y, owner.z);
            var local = new RaySegment(ray.start.subtract(offset), ray.end.subtract(offset));
            intersectDistanceSquared(local, shape, owner.x, owner.y, owner.z);
            return face == null ? null : new Hit(t, offset.add(x, y, z), face, faces);
        }

        public double intersectDistanceSquared(RaySegment ray, CollisionBox shape) {
            return intersectDistanceSquared(ray, shape, 0, 0, 0);
        }

        private double intersectDistanceSquared(RaySegment ray, CollisionBox shape, int ox, int oy, int oz) {
            distance = Double.POSITIVE_INFINITY;
            face = null;
            if (shape instanceof SimpleCollisionBox box) {
                clip(ray, box, ox, oy, oz);
            } else {
                boxes.clear();
                shape.downCast(boxes);
                for (int i = 0; i < boxes.size(); i++) clip(ray, boxes.get(i), ox, oy, oz);
            }
            return distance;
        }

        private void clip(RaySegment ray, SimpleCollisionBox box, int ox, int oy, int oz) {
            clips++;
            Vector3d a = ray.start;
            double dx = ray.end.x - a.x, dy = ray.end.y - a.y, dz = ray.end.z - a.z;
            if (modern) {
                if (dx > MODERN_EPSILON) plane(a, dx, dy, dz, (box.minX - a.x) / dx, box, BlockFace.WEST, 0, 0, 0);
                else if (dx < -MODERN_EPSILON) plane(a, dx, dy, dz, (box.maxX - a.x) / dx, box, BlockFace.EAST, 0, 0, 0);
                if (dy > MODERN_EPSILON) plane(a, dx, dy, dz, (box.minY - a.y) / dy, box, BlockFace.DOWN, 0, 0, 0);
                else if (dy < -MODERN_EPSILON) plane(a, dx, dy, dz, (box.maxY - a.y) / dy, box, BlockFace.UP, 0, 0, 0);
                if (dz > MODERN_EPSILON) plane(a, dx, dy, dz, (box.minZ - a.z) / dz, box, BlockFace.NORTH, 0, 0, 0);
                else if (dz < -MODERN_EPSILON) plane(a, dx, dy, dz, (box.maxZ - a.z) / dz, box, BlockFace.SOUTH, 0, 0, 0);
                return;
            }
            if (dx * dx >= PARALLEL_SQUARED) {
                plane(a, dx, dy, dz, ((box.minX - ox) - a.x) / dx, box, BlockFace.WEST, ox, oy, oz);
                plane(a, dx, dy, dz, ((box.maxX - ox) - a.x) / dx, box, BlockFace.EAST, ox, oy, oz);
            }
            if (dy * dy >= PARALLEL_SQUARED) {
                plane(a, dx, dy, dz, ((box.minY - oy) - a.y) / dy, box, BlockFace.DOWN, ox, oy, oz);
                plane(a, dx, dy, dz, ((box.maxY - oy) - a.y) / dy, box, BlockFace.UP, ox, oy, oz);
            }
            if (dz * dz >= PARALLEL_SQUARED) {
                plane(a, dx, dy, dz, ((box.minZ - oz) - a.z) / dz, box, BlockFace.NORTH, ox, oy, oz);
                plane(a, dx, dy, dz, ((box.maxZ - oz) - a.z) / dz, box, BlockFace.SOUTH, ox, oy, oz);
            }
        }

        private void plane(Vector3d a, double dx, double dy, double dz, double u, SimpleCollisionBox box, BlockFace side,
                           int ox, int oy, int oz) {
            if (modern ? !(u > 0 && u < 1) : !(u >= 0 && u <= 1)) return;
            double px = a.x + dx * u, py = a.y + dy * u, pz = a.z + dz * u;
            if (side.getModX() == 0 && outside(px, box.minX - ox, box.maxX - ox)
                    || side.getModY() == 0 && outside(py, box.minY - oy, box.maxY - oy)
                    || side.getModZ() == 0 && outside(pz, box.minZ - oz, box.maxZ - oz)) return;

            // Preserve rounded distance and first-plane ordering for the legacy adapter.
            double d = GrimMath.square(a.x - px) + GrimMath.square(a.y - py) + GrimMath.square(a.z - pz);
            if (face == null || (modern ? u < t : d < distance)) {
                int previousFaces = face != null && Math.abs(u - t) <= FACE_TIE ? faces : 0;
                distance = d;
                t = u;
                x = px;
                y = py;
                z = pz;
                face = side;
                faces = previousFaces | 1 << side.ordinal();
            } else if (Math.abs(u - t) <= FACE_TIE) {
                faces |= 1 << side.ordinal();
            }
        }

        private boolean outside(double point, double min, double max) {
            return modern ? point <= min - MODERN_EPSILON || point >= max + MODERN_EPSILON
                    : point < min || point > max;
        }
    }
}
