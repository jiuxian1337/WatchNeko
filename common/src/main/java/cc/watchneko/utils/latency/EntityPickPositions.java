package cc.watchneko.utils.latency;

import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.teleport.RelativeFlag;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.*;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

import java.util.function.UnaryOperator;

/** Conservative native-client position bounds for non-player entity picking. */
public final class EntityPickPositions {
    private static final double MAX_SPAN = 16;
    private final Int2ObjectOpenHashMap<Slot> entities = new Int2ObjectOpenHashMap<>();
    private final IntOpenHashSet sentIds = new IntOpenHashSet();

    private record State(Vector3d codec, Vector3d min, Vector3d max, boolean stationary) {
        State extend(Vector3d nextCodec, Vector3d low, Vector3d high) {
            var nextMin = new Vector3d(Math.min(min.x, low.x), Math.min(min.y, low.y), Math.min(min.z, low.z));
            var nextMax = new Vector3d(Math.max(max.x, high.x), Math.max(max.y, high.y), Math.max(max.z, high.z));
            boolean unchanged = stationary && same(nextMin, nextCodec) && same(nextMax, nextCodec);
            return new State(nextCodec, nextMin, nextMax, unchanged);
        }

    }

    private static final class Slot {
        final State state;
        boolean confirmed;

        Slot(State state) {
            this.state = state;
        }
    }

    public record PositionRange(Vector3d base, Vector3d min, Vector3d max, boolean stationary) {}

    public void onPacket(PacketSendEvent event, PacketWrapper<?> original, MovementReceipts receipts, boolean priorRewrite) {
        if (sentIds.isEmpty() && !(original instanceof WrapperPlayServerSpawnLivingEntity)
                && !(original instanceof WrapperPlayServerSpawnEntity spawn
                && spawn.getEntityType() != EntityTypes.INTERACTION && spawn.getEntityType() != EntityTypes.PLAYER)) return;
        event.getTasksAfterSend().add(() -> {
            if (event.isCancelled()) return;
            var encoded = event.getLastUsedWrapper();
            var sent = encoded == null ? original : encoded;
            if (encoded == null && priorRewrite || sent.getClass() != original.getClass()) {
                sentIds.clear();
                receipts.packetWritten(entities::clear, receipt -> {});
                return;
            }
            apply(sent, receipts);
        });
    }

    private void apply(PacketWrapper<?> packet, MovementReceipts receipts) {
        if (packet instanceof WrapperPlayServerSpawnEntity spawn) {
            int id = spawn.getEntityId();
            if (spawn.getEntityType() == EntityTypes.INTERACTION || spawn.getEntityType() == EntityTypes.PLAYER) {
                remove(id, receipts);
                return;
            }
            spawn(id, spawn.getPosition(), spawn.getVelocity().orElse(null), receipts);
        } else if (packet instanceof WrapperPlayServerSpawnLivingEntity spawn) {
            spawn(spawn.getEntityId(), spawn.getPosition(), spawn.getVelocity(), receipts);
        } else if (packet instanceof WrapperPlayServerDestroyEntities destroy) {
            for (int id : destroy.getEntityIds()) remove(id, receipts);
        } else if (packet instanceof WrapperPlayServerEntityRelativeMove move) {
            move(receipts, move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ());
        } else if (packet instanceof WrapperPlayServerEntityRelativeMoveAndRotation move) {
            move(receipts, move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ());
        } else if (packet instanceof WrapperPlayServerEntityPositionSync sync) {
            var pos = sync.getValues().getPosition();
            change(receipts, sync.getId(), state -> state.extend(pos, pos, pos));
        } else if (packet instanceof WrapperPlayServerEntityTeleport teleport) {
            var offset = teleport.getPosition();
            var relative = teleport.getRelativeFlags();
            change(receipts, teleport.getEntityId(), state -> {
                var low = new Vector3d(relative.has(RelativeFlag.X) ? state.min.x + offset.x : offset.x,
                        relative.has(RelativeFlag.Y) ? state.min.y + offset.y : offset.y,
                        relative.has(RelativeFlag.Z) ? state.min.z + offset.z : offset.z);
                var high = new Vector3d(relative.has(RelativeFlag.X) ? state.max.x + offset.x : offset.x,
                        relative.has(RelativeFlag.Y) ? state.max.y + offset.y : offset.y,
                        relative.has(RelativeFlag.Z) ? state.max.z + offset.z : offset.z);
                var codec = new Vector3d(relative.has(RelativeFlag.X) ? state.codec.x + offset.x : offset.x,
                        relative.has(RelativeFlag.Y) ? state.codec.y + offset.y : offset.y,
                        relative.has(RelativeFlag.Z) ? state.codec.z + offset.z : offset.z);
                return state.extend(codec, low, high);
            });
        } else if (packet instanceof WrapperPlayServerEntityVelocity velocity) {
            invalidate(velocity.getEntityId(), receipts);
        } else if (packet instanceof WrapperPlayServerSetPassengers passengers) {
            receipts.packetWritten(this::invalidateAll, receipt -> {});
        } else if (packet instanceof WrapperPlayServerEntityMetadata metadata) {
            change(receipts, metadata.getEntityId(), state -> state);
        } else if (packet instanceof WrapperPlayServerUpdateAttributes attributes) {
            if (attributes.getProperties().stream().anyMatch(property -> Attributes.SCALE.equals(property.getAttribute())))
                invalidate(attributes.getEntityId(), receipts);
        }
    }

    private void spawn(int id, Vector3d pos, Vector3d velocity, MovementReceipts receipts) {
        sentIds.add(id);
        if (velocity == null || velocity.x == 0 && velocity.y == 0 && velocity.z == 0) {
            var slot = new Slot(new State(pos, pos, pos, true));
            receipts.packetWritten(() -> entities.put(id, slot), receipt -> slot.confirmed = true);
        }
    }

    private void remove(int id, MovementReceipts receipts) {
        if (sentIds.remove(id)) receipts.packetWritten(() -> entities.remove(id), receipt -> {});
    }

    private void invalidate(int id, MovementReceipts receipts) {
        if (sentIds.contains(id)) receipts.packetWritten(() -> entities.remove(id), receipt -> {});
    }

    private void change(MovementReceipts receipts, int id, UnaryOperator<State> update) {
        if (!sentIds.contains(id)) return;
        var changed = new Slot[1];
        receipts.packetWritten(() -> {
            var previous = entities.get(id);
            if (previous == null) return;
            var next = update.apply(previous.state);
            if (!bounded(next.min) || !bounded(next.max) || next.max.x - next.min.x > MAX_SPAN
                    || next.max.y - next.min.y > MAX_SPAN || next.max.z - next.min.z > MAX_SPAN) {
                entities.remove(id);
            } else {
                entities.put(id, changed[0] = new Slot(next));
            }
        }, receipt -> {
            if (changed[0] != null) changed[0].confirmed = true;
        });
    }

    private void move(MovementReceipts receipts, int id, double dx, double dy, double dz) {
        change(receipts, id, state -> {
            var base = state.codec;
            var next = new Vector3d(decode(base.x, dx), decode(base.y, dy), decode(base.z, dz));
            return state.extend(next, next, next);
        });
    }

    private static double decode(double position, double delta) {
        int steps = (short) (delta * 4096);
        return steps == 0 ? position : (Math.round(position * 4096) + steps) / 4096.0;
    }

    private static boolean bounded(Vector3d position) {
        return Math.abs(position.x) <= 30_000_000 && Math.abs(position.y) <= 30_000_000
                && Math.abs(position.z) <= 30_000_000;
    }

    private static boolean same(Vector3d first, Vector3d second) {
        return first.x == second.x && first.y == second.y && first.z == second.z;
    }

    public PositionRange range(int id) {
        var slot = entities.get(id);
        if (slot == null || !slot.confirmed || slot.state.max.x - slot.state.min.x > MAX_SPAN
                || slot.state.max.y - slot.state.min.y > MAX_SPAN || slot.state.max.z - slot.state.min.z > MAX_SPAN) return null;
        var state = slot.state;
        return new PositionRange(state.codec, state.min, state.max, state.stationary);
    }

    public SimpleCollisionBox envelope(int id, SimpleCollisionBox current, Vector3d position) {
        var range = range(id);
        if (range == null) return null;
        var low = current.copy().offset(range.min.x - position.x, range.min.y - position.y, range.min.z - position.z);
        var high = current.copy().offset(range.max.x - position.x, range.max.y - position.y, range.max.z - position.z);
        low.encompass(high);
        return low;
    }

    public void invalidateAll() {
        sentIds.clear();
        entities.clear();
    }

    public void beginWorld() {
        invalidateAll();
    }
}
