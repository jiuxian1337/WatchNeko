package cc.watchneko.utils.latency;

import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.teleport.RelativeFlag;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.*;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;

import java.util.ArrayList;
import java.util.function.UnaryOperator;

/** Crosshair geometry for native Interaction entities, independent of movement and combat boxes. */
public final class InteractionPickState {
    private static final double MAX_SPAN = 16;
    private final Int2ObjectOpenHashMap<Slot> entities = new Int2ObjectOpenHashMap<>();
    // Includes spawns in a bundle whose closing delimiter has not been written yet.
    private final IntOpenHashSet sentIds = new IntOpenHashSet();

    private record State(Vector3d position, Vector3d packetBase, float width, float height,
                         Vector3d min, Vector3d max, boolean stationary, IntSet possibleVehicles) {
        State moved(Vector3d pos, Vector3d base) {
            var low = new Vector3d(Math.min(min.x, pos.x), Math.min(min.y, pos.y), Math.min(min.z, pos.z));
            var high = new Vector3d(Math.max(max.x, pos.x), Math.max(max.y, pos.y), Math.max(max.z, pos.z));
            boolean exact = stationary && same(low, pos) && same(high, pos);
            return new State(possibleVehicles.isEmpty() ? pos : null, base, width, height,
                    low, high, exact, possibleVehicles);
        }

        State passengers(int vehicle, boolean aboard) {
            if (possibleVehicles.contains(vehicle) == aboard) return this;
            var vehicles = new IntOpenHashSet(possibleVehicles);
            if (aboard) vehicles.add(vehicle);
            else vehicles.remove(vehicle);
            return new State(null, packetBase, width, height, min, max, false, vehicles);
        }
    }

    private static final class Slot {
        final State state;
        boolean confirmed;

        Slot(State state) {
            this.state = state;
        }
    }

    public record PickBox(Vector3d position, SimpleCollisionBox bounds, boolean stationary) {}

    public void onPacket(PacketSendEvent event, PacketWrapper<?> original, MovementReceipts receipts) {
        if (sentIds.isEmpty() && !(original instanceof WrapperPlayServerSpawnEntity spawn
                && spawn.getEntityType() == EntityTypes.INTERACTION)) return;
        event.getTasksAfterSend().add(() -> {
            if (event.isCancelled()) return;
            var sent = event.needsReEncode() ? event.getLastUsedWrapper() : original;
            if (sent != null && sent.getClass() == original.getClass()) {
                apply(sent, receipts);
            } else {
                sentIds.clear();
                receipts.packetWritten(entities::clear, receipt -> {});
            }
        });
    }

    private void apply(PacketWrapper<?> sent, MovementReceipts receipts) {
        if (sent instanceof WrapperPlayServerSpawnEntity spawn) {
            int id = spawn.getEntityId();
            if (spawn.getEntityType() == EntityTypes.INTERACTION) {
                var pos = spawn.getPosition();
                sentIds.add(id);
                change(receipts, id, state -> new State(pos, pos, 1f, 1f, pos, pos, true, IntSet.of()));
            } else remove(receipts, id);
        } else if (sent instanceof WrapperPlayServerDestroyEntities destroy) {
            for (int id : destroy.getEntityIds()) remove(receipts, id);
        } else if (sent instanceof WrapperPlayServerEntityMetadata metadata) {
            int id = metadata.getEntityId();
            if (!sentIds.contains(id)) return;
            Float width = null, height = null;
            for (var data : metadata.getEntityMetadata()) {
                if (data.getIndex() == 8) width = data.getValue() instanceof Float value ? value : Float.NaN;
                if (data.getIndex() == 9) height = data.getValue() instanceof Float value ? value : Float.NaN;
            }
            if (width != null || height != null) {
                Float w = width, h = height;
                change(receipts, id, s -> s == null ? null : new State(s.position, s.packetBase, w == null ? s.width : w,
                        h == null ? s.height : h, s.min, s.max, s.stationary, s.possibleVehicles));
            }
        } else if (sent instanceof WrapperPlayServerEntityPositionSync sync) {
            var pos = sync.getValues().getPosition();
            change(receipts, sync.getId(), s -> s == null ? null : s.moved(pos, pos));
        } else if (sent instanceof WrapperPlayServerEntityRelativeMove move) {
            moveRelative(receipts, move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ());
        } else if (sent instanceof WrapperPlayServerEntityRelativeMoveAndRotation move) {
            moveRelative(receipts, move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ());
        } else if (sent instanceof WrapperPlayServerEntityTeleport teleport) {
            var pos = teleport.getPosition();
            var relative = teleport.getRelativeFlags();
            // Teleport changes the pick position but leaves the relative move codec untouched.
            boolean x = relative != null && relative.has(RelativeFlag.X),
                    y = relative != null && relative.has(RelativeFlag.Y),
                    z = relative != null && relative.has(RelativeFlag.Z);
            change(receipts, teleport.getEntityId(), s -> {
                if (s == null) return null;
                if (!(x || y || z)) return s.moved(pos, s.packetBase);
                var base = s.position;
                return base == null ? s : s.moved(new Vector3d(
                        x ? base.x + pos.x : pos.x, y ? base.y + pos.y : pos.y, z ? base.z + pos.z : pos.z), s.packetBase);
            });
        } else if (sent instanceof WrapperPlayServerSetPassengers passengers) {
            var aboard = new IntOpenHashSet(passengers.getPassengers());
            int vehicle = passengers.getEntityId();
            var changed = new ArrayList<Slot>();
            receipts.packetWritten(() -> {
                for (var entry : entities.int2ObjectEntrySet()) {
                    var previous = entry.getValue().state;
                    // A mount can be ignored (e.g. when the vehicle is absent). Keep earlier mounts possible.
                    var next = previous.passengers(vehicle, aboard.contains(entry.getIntKey()));
                    if (next != previous) {
                        var slot = new Slot(next);
                        entry.setValue(slot);
                        changed.add(slot);
                    }
                }
            }, receipt -> changed.forEach(slot -> slot.confirmed = true));
        }
    }

    private void remove(MovementReceipts receipts, int id) {
        if (sentIds.remove(id)) receipts.packetWritten(() -> entities.remove(id), receipt -> {});
    }

    private void change(MovementReceipts receipts, int id, UnaryOperator<State> change) {
        if (!sentIds.contains(id)) return;
        var slots = new Slot[1];
        receipts.packetWritten(() -> {
            var previous = entities.get(id);
            var next = change.apply(previous == null ? null : previous.state);
            if (next != null) entities.put(id, slots[0] = new Slot(next));
        }, receipt -> {
            if (slots[0] != null) slots[0].confirmed = true;
        });
    }

    private void moveRelative(MovementReceipts receipts, int id, double dx, double dy, double dz) {
        change(receipts, id, s -> {
            if (s == null) return null;
            var base = s.packetBase;
            var pos = new Vector3d(decode(base.x, dx), decode(base.y, dy), decode(base.z, dz));
            return s.moved(pos, pos);
        });
    }

    private static double decode(double position, double delta) {
        // PacketEvents writes relative deltas as signed shorts on these protocols.
        int steps = (short) (delta * 4096);
        return steps == 0 ? position : (Math.round(position * 4096) + steps) / 4096.0;
    }

    public PickBox confirmedBox(int id) {
        var slot = entities.get(id);
        if (slot == null || !slot.confirmed || slot.state.position == null) return null;
        var s = slot.state;
        var p = s.position;
        // The vanilla entity section search extends two blocks horizontally and four below its query.
        if (!(s.width > 0 && s.width <= 4 && s.height > 0 && s.height <= 4) ||
                !bounded(p) || !bounded(s.min) || !bounded(s.max)
                || s.max.x - s.min.x > MAX_SPAN || s.max.y - s.min.y > MAX_SPAN
                || s.max.z - s.min.z > MAX_SPAN) return null;
        double half = s.width / 2f;
        return new PickBox(p, new SimpleCollisionBox(s.min.x - half, s.min.y, s.min.z - half,
                s.max.x + half, s.max.y + s.height, s.max.z + half), s.stationary);
    }

    private static boolean bounded(Vector3d position) {
        return Math.abs(position.x) <= 30_000_000 && Math.abs(position.y) <= 30_000_000
                && Math.abs(position.z) <= 30_000_000;
    }

    private static boolean same(Vector3d first, Vector3d second) {
        return first.x == second.x && first.y == second.y && first.z == second.z;
    }

    public void beginWorld() {
        sentIds.clear();
        entities.clear();
    }
}
