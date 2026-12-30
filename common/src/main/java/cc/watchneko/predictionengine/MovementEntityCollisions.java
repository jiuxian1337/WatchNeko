package cc.watchneko.predictionengine;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.data.packetentity.PacketEntityHappyGhast;
import cc.watchneko.utils.data.packetentity.PacketEntityShulker;
import cc.watchneko.utils.latency.CompensatedEntities;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.BlockFace;

import java.util.ArrayList;
import java.util.List;

/** Keeps each entity at one possible location in each collision solve. */
final class MovementEntityCollisions {
    static final int MAX_WORLDS = 16;
    private static final double LEGACY_BOAT_HEIGHT_ADJUSTMENT = (double) 0.6F - 0.5625;
    private static final double VIA_REWIND_BOAT_Y_OFFSET = 6.0 / 32.0;

    private MovementEntityCollisions() {}

    static List<HardEntity> snapshot(PlayerData player) {
        CompensatedEntities entities = player.compensatedEntities;
        PacketEntity vehicle = player.getVehicle();
        PacketEntity ownRoot = CompensatedEntities.ridingRoot(entities.self);
        ClientVersion version = player.getClientVersion();
        boolean steeringBoat = vehicle != null && vehicle.isBoat;
        boolean legacyClient = version.isOlderThan(ClientVersion.V_1_9);
        boolean translated = legacyClient && PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_9);
        List<HardEntity> snapshot = new ArrayList<>();
        for (PacketEntity entity : entities.entityMap.values()) {
            if (entity == vehicle || entity == entities.self || entity.confirmedDead || entities.isUntrackedRider(entity)) continue;
            if (entity.riding != null && CompensatedEntities.ridingRoot(entity) == ownRoot) continue;

            PacketEntityShulker.PeekStep peek = null;
            boolean needsTopContact = false;
            boolean striderRide = vehicle != null && vehicle.type == EntityTypes.STRIDER && entity.type == EntityTypes.STRIDER;
            if (entity instanceof PacketEntityShulker shulker && version.isNewerThanOrEquals(ClientVersion.V_1_9)) {
                peek = shulker.peekStep();
            } else if (!entity.isBoat && !(steeringBoat && entity.isPushable()) && !striderRide) {
                if (!(entity instanceof PacketEntityHappyGhast ghast) || version.isOlderThan(ClientVersion.V_1_21_6)
                        || ghast.isBaby || ghast.hasPassenger(entities.self)) continue;
                if (!ghast.staysStill && !(vehicle instanceof PacketEntityHappyGhast && !ghast.passengers.isEmpty())) {
                    if (vehicle != null) continue;
                    needsTopContact = true;
                }
            }

            boolean legacyBoat = legacyClient && entity.isBoat;
            SimpleCollisionBox envelope = entity.getPossibleCollisionBoxes();
            if (peek != null) envelope = peek.expand(peek.closedBox(envelope), Math.max(peek.current(), peek.next()));
            if (legacyBoat) {
                envelope.maxY += LEGACY_BOAT_HEIGHT_ADJUSTMENT;
                // ViaRewind raises a downgraded boat's spawn and absolute movement packets.
                if (translated) envelope.maxY += VIA_REWIND_BOAT_Y_OFFSET;
            }
            snapshot.add(new HardEntity(entity, envelope, peek, needsTopContact, legacyBoat));
        }
        return snapshot;
    }

    static List<List<Collider>> worlds(List<HardEntity> snapshot, SimpleCollisionBox sweep, double actorFeet, boolean includePushes) {
        List<List<Collider>> worlds = List.of(List.of());
        for (HardEntity entity : snapshot) {
            if (!entity.envelope.isCollided(sweep)) continue;
            if (!entity.resolve()) return null;
            worlds = add(worlds, entity.positions, sweep, entity.needsTopContact ? actorFeet : Double.POSITIVE_INFINITY, includePushes);
            if (worlds == null) return null;
        }
        return worlds;
    }

    static boolean mayPush(List<HardEntity> snapshot, SimpleCollisionBox body) {
        for (HardEntity entity : snapshot) {
            var peek = entity.peek;
            if (peek != null && (peek.current() > peek.previous() || peek.next() > peek.current())
                    && entity.envelope.isCollided(body)) return true;
        }
        return false;
    }

    static final class HardEntity {
        private final PacketEntity entity;
        private final SimpleCollisionBox envelope;
        private final PacketEntityShulker.PeekStep peek;
        private final boolean needsTopContact;
        private final boolean legacyBoat;
        private List<Collider> positions;
        private boolean complete;

        private HardEntity(PacketEntity entity, SimpleCollisionBox envelope, PacketEntityShulker.PeekStep peek,
                           boolean needsTopContact, boolean legacyBoat) {
            this.entity = entity;
            this.envelope = envelope;
            this.peek = peek;
            this.needsTopContact = needsTopContact;
            this.legacyBoat = legacyBoat;
        }

        // Entity interpolation and receipts advance on the connection loop, outside the prediction frame.
        private boolean resolve() {
            if (positions == null) {
                List<SimpleCollisionBox> boxes = new ArrayList<>();
                complete = entity.appendMovementBoxes(boxes);
                positions = new ArrayList<>();
                if (complete) {
                    for (SimpleCollisionBox box : boxes) {
                        if (peek == null) {
                            if (legacyBoat) box.maxY += LEGACY_BOAT_HEIGHT_ADJUSTMENT;
                            positions.add(new Collider(box));
                        } else {
                            SimpleCollisionBox closed = peek.closedBox(box);
                            positions.add(shulkerPosition(closed, peek, peek.previous(), peek.current()));
                            if (peek.previous() != peek.current() || peek.current() != peek.next()) {
                                positions.add(shulkerPosition(closed, peek, peek.current(), peek.next()));
                            }
                        }
                    }
                }
            }
            return complete;
        }
    }

    static Collider shulkerPosition(SimpleCollisionBox box, PacketEntityShulker.PeekStep peek, float from, float to) {
        SimpleCollisionBox shape = peek.expand(box, to);
        if (to <= from) return new Collider(shape);
        return new Collider(shape, peek.opening(), peek.growth(from, to));
    }

    record Collider(SimpleCollisionBox box, BlockFace opening, double growth) {
        Collider(SimpleCollisionBox box) {
            this(box, null, 0.0);
        }

        boolean touchesOpening(SimpleCollisionBox actor) {
            if (growth <= 0 || !box.isIntersected(actor)) return false;
            return switch (opening) {
                case EAST -> actor.maxX > box.maxX - growth;
                case WEST -> actor.minX < box.minX + growth;
                case UP -> actor.maxY > box.maxY - growth;
                case DOWN -> actor.minY < box.minY + growth;
                case SOUTH -> actor.maxZ > box.maxZ - growth;
                case NORTH -> actor.minZ < box.minZ + growth;
                default -> false;
            };
        }
    }

    static List<List<Collider>> add(List<List<Collider>> worlds, List<Collider> positions,
                                     SimpleCollisionBox sweep, double actorFeet, boolean includePushes) {
        boolean outside = false;
        List<Collider> relevant = new ArrayList<>();
        for (Collider collider : positions) {
            if (!collider.box.isCollided(sweep) || actorFeet < collider.box.maxY - SimpleCollisionBox.COLLISION_EPSILON) {
                outside = true;
                continue;
            }
            boolean duplicate = false;
            for (Collider existing : relevant) {
                if (sameBox(existing.box, collider.box)
                        && (!includePushes || (existing.growth == collider.growth && existing.opening == collider.opening))) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) relevant.add(collider);
        }
        if (relevant.isEmpty()) return worlds;
        int count = worlds.size() * (relevant.size() + (outside ? 1 : 0));
        if (count > MAX_WORLDS) return null;

        List<List<Collider>> result = new ArrayList<>(count);
        for (List<Collider> world : worlds) {
            if (outside) result.add(world);
            for (Collider box : relevant) {
                List<Collider> variant = new ArrayList<>(world.size() + 1);
                variant.addAll(world);
                variant.add(box);
                result.add(variant);
            }
        }
        return result;
    }

    private static boolean sameBox(SimpleCollisionBox first, SimpleCollisionBox second) {
        return first.minX == second.minX && first.minY == second.minY && first.minZ == second.minZ
                && first.maxX == second.maxX && first.maxY == second.maxY && first.maxZ == second.maxZ;
    }
}
