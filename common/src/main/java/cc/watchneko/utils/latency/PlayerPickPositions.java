package cc.watchneko.utils.latency;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.pose.EntityPose;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.teleport.RelativeFlag;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.*;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.Optional;
import java.util.UUID;

/** Native remote-player positions for picking. Interpolation time is not inferred from combat boxes. */
public final class PlayerPickPositions {
    private static final int SLEEPING_POSITION = 14;
    private static final int POSITION_BUDGET = 64;
    private static final int DISPLACEMENT_COLUMNS = 4096;
    private static final double MARGIN = 1e-6;
    // The end of the tick containing a receipt need not follow a remote entity tick.
    private static final long SETTLE_TICKS = 4;
    private final Int2ObjectOpenHashMap<State> players = new Int2ObjectOpenHashMap<>();
    private final IntOpenHashSet sentPlayers = new IntOpenHashSet();
    private final LongOpenHashSet displacement = new LongOpenHashSet();
    private final Long2ObjectOpenHashMap<ColumnReceipt> tickingColumns = new Long2ObjectOpenHashMap<>();
    private boolean unknownDisplacement;
    private long tick, runningSince, tickControl;
    private int centerX, centerZ, radius = 5;
    private boolean viewKnown = true;

    private static final class State {
        final UUID uuid;
        Vector3d codec, min, max;
        Destination destination;
        boolean settled = true;
        boolean confirmed;
        PoseReceipt pose = new PoseReceipt(EntityPose.STANDING);
        boolean defaultScale = true;

        State(UUID uuid, Vector3d position) {
            this.uuid = uuid;
            codec = min = max = position;
        }
    }

    private static final class Destination {
        final Vector3d position;
        long confirmedAt = Long.MAX_VALUE;

        Destination(Vector3d position) {
            this.position = position;
        }
    }

    static final class ColumnReceipt {
        long confirmedAt = Long.MAX_VALUE;
    }

    private static final class PoseReceipt {
        EntityPose confirmed;

        PoseReceipt(EntityPose confirmed) {
            this.confirmed = confirmed;
        }
    }

    public record Bounds(SimpleCollisionBox envelope, Vector3d stationary, EntityPose pose) {}

    public static boolean enabled(PlayerData player) {
        var client = player.getClientVersion();
        return (client == ClientVersion.V_1_21_4 || client == ClientVersion.V_1_21_5)
                && client == CompensatedWorld.blockVersion && player.movementSimulation.isUnified()
                && !player.movementSimulation.readsTranslatedTickEnd();
    }

    public void onPacket(PacketSendEvent event, PacketWrapper<?> original, MovementReceipts receipts, boolean priorRewrite) {
        boolean control = original instanceof WrapperPlayServerTickingState || original instanceof WrapperPlayServerUpdateViewPosition
                || original instanceof WrapperPlayServerUpdateViewDistance;
        if (!control && (unknownDisplacement || sentPlayers.isEmpty() && !(original instanceof WrapperPlayServerSpawnEntity spawn
                && spawn.getEntityType() == EntityTypes.PLAYER))) return;
        event.getTasksAfterSend().add(() -> {
            if (event.isCancelled()) return;
            var encoded = event.getLastUsedWrapper();
            var sent = encoded == null ? original : encoded;
            if (encoded == null && priorRewrite || sent.getClass() != original.getClass()) {
                if (control) {
                    if (original instanceof WrapperPlayServerTickingState) trackTickState(receipts, true);
                    else receipts.packetWritten(() -> {
                        viewKnown = false;
                        tickingColumns.clear();
                    }, receipt -> {});
                } else {
                    sentPlayers.clear();
                    receipts.packetWritten(players::clear, receipt -> {});
                }
                return;
            }
            if (sent instanceof WrapperPlayServerTickingState state) {
                trackTickState(receipts, state.isFrozen());
                return;
            }
            if (sent instanceof WrapperPlayServerUpdateViewDistance distance) {
                receipts.packetWritten(() -> view(centerX, centerZ, Math.max(2, Math.min(distance.getViewDistance(), 32)) + 3),
                        receipt -> {});
                return;
            }
            if (sent instanceof WrapperPlayServerUpdateViewPosition center) {
                receipts.packetWritten(() -> view(center.getChunkX(), center.getChunkZ(), radius), receipt -> {});
                return;
            }
            if (sent instanceof WrapperPlayServerSpawnEntity spawn) {
                int id = spawn.getEntityId();
                if (spawn.getEntityType() != EntityTypes.PLAYER || spawn.getUUID().isEmpty()) {
                    if (sentPlayers.remove(id)) receipts.packetWritten(() -> players.remove(id), receipt -> {});
                    return;
                }
                sentPlayers.add(id);
                var state = new State(spawn.getUUID().get(), spawn.getPosition());
                receipts.packetWritten(() -> {
                    if (unknownDisplacement || touchesDisplacement(state)) players.remove(id);
                    else players.put(id, state);
                }, receipt -> state.confirmed = true);
                return;
            }
            boolean relevant;
            if (sent instanceof WrapperPlayServerDestroyEntities destroy) {
                relevant = false;
                for (int id : destroy.getEntityIds()) relevant |= sentPlayers.remove(id);
            } else if (sent instanceof WrapperPlayServerSetPassengers mount) {
                relevant = false;
                for (int id : mount.getPassengers()) relevant |= sentPlayers.contains(id);
            } else {
                int id = entityId(sent);
                relevant = sentPlayers.contains(id);
            }
            if (!relevant) return;
            if (sent instanceof WrapperPlayServerEntityMetadata metadata) {
                metadata(metadata, receipts);
            } else if (sent instanceof WrapperPlayServerUpdateAttributes attributes) {
                attributes(attributes, receipts);
            } else {
                boolean rotationKeepsDestination = sent instanceof WrapperPlayServerEntityRotation
                        && event.getServerVersion().toClientVersion() == ClientVersion.V_1_21_4;
                State[] changed = new State[1];
                Destination[] destination = new Destination[1];
                receipts.packetWritten(() -> {
                    changed[0] = apply(sent, rotationKeepsDestination);
                    if (changed[0] != null) destination[0] = changed[0].destination;
                }, receipt -> {
                    if (destination[0] != null) destination[0].confirmedAt = tick;
                });
            }
        });
    }

    private static int entityId(PacketWrapper<?> packet) {
        if (packet instanceof WrapperPlayServerEntityPositionSync p) return p.getId();
        if (packet instanceof WrapperPlayServerEntityVelocity p) return p.getEntityId();
        if (packet instanceof WrapperPlayServerEntityRelativeMove p) return p.getEntityId();
        if (packet instanceof WrapperPlayServerEntityRelativeMoveAndRotation p) return p.getEntityId();
        if (packet instanceof WrapperPlayServerEntityRotation p) return p.getEntityId();
        if (packet instanceof WrapperPlayServerEntityTeleport p) return p.getEntityId();
        if (packet instanceof WrapperPlayServerEntityMetadata p) return p.getEntityId();
        return ((WrapperPlayServerUpdateAttributes) packet).getEntityId();
    }

    private State apply(PacketWrapper<?> sent, boolean rotationKeepsDestination) {
        if (sent instanceof WrapperPlayServerDestroyEntities destroy) {
            for (int id : destroy.getEntityIds()) players.remove(id);
        } else if (sent instanceof WrapperPlayServerEntityVelocity velocity) {
            // RemotePlayer interpolates velocity but does not apply it to position.
            return null;
        } else if (sent instanceof WrapperPlayServerEntityPositionSync sync) {
            var state = moving(sync.getId());
            if (state != null) {
                state.codec = sync.getValues().getPosition();
                // A new target remains conservative until its native interpolation window has passed.
                return extend(sync.getId(), state, state.codec, state.codec, true);
            }
        } else if (sent instanceof WrapperPlayServerEntityRelativeMove move) {
            return relativeMove(move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ());
        } else if (sent instanceof WrapperPlayServerEntityRelativeMoveAndRotation move) {
            return relativeMove(move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ());
        } else if (sent instanceof WrapperPlayServerEntityRotation rotation) {
            var state = moving(rotation.getEntityId());
            if (state != null && !state.settled) {
                // 1.21.4 keeps its lerp destination. 1.21.5 uses the rendered position at packet handling.
                state.destination = rotationKeepsDestination && state.destination != null
                        ? new Destination(state.destination.position) : null;
                return state;
            }
        } else if (sent instanceof WrapperPlayServerEntityTeleport teleport) {
            int id = teleport.getEntityId();
            var state = moving(id);
            if (state != null) {
                // A relative teleport can use the rendered position or its lerp destination.
                var offset = teleport.getPosition();
                var flags = teleport.getRelativeFlags();
                var min = teleport(state.min, offset, flags);
                var max = teleport(state.max, offset, flags);
                return extend(id, state, min, max, state.settled && min.equals(max));
            }
        } else if (sent instanceof WrapperPlayServerSetPassengers mount) {
            for (int id : mount.getPassengers()) players.remove(id);
        }
        return null;
    }

    private void metadata(WrapperPlayServerEntityMetadata packet, MovementReceipts receipts) {
        int id = packet.getEntityId();
        for (var data : packet.getEntityMetadata()) {
            if (data.getIndex() == SLEEPING_POSITION &&
                    !(data.getValue() instanceof Optional<?> position && position.isEmpty())) {
                receipts.packetWritten(() -> players.remove(id), receipt -> {});
                return;
            }
            if (data.getIndex() == 6) {
                var observed = new PoseReceipt(null);
                var pose = data.getValue() instanceof EntityPose value ? value : null;
                receipts.packetWritten(() -> {
                    var state = players.get(id);
                    if (state != null) state.pose = observed;
                }, receipt -> observed.confirmed = pose);
            }
        }
    }

    private void attributes(WrapperPlayServerUpdateAttributes packet, MovementReceipts receipts) {
        int id = packet.getEntityId();
        for (var property : packet.getProperties()) {
            if (!Attributes.SCALE.equals(property.getAttribute())
                    || property.getValue() == 1 && property.getModifiers().isEmpty()) continue;
            // A receipt cannot establish when a scaled player refreshed its dimensions.
            receipts.packetWritten(() -> {
                var state = players.get(id);
                if (state != null) state.defaultScale = false;
            }, receipt -> {});
        }
    }

    private State relativeMove(int id, double dx, double dy, double dz) {
        var state = moving(id);
        if (state == null) return null;
        var base = state.codec;
        state.codec = new Vector3d(delta(base.x, dx), delta(base.y, dy), delta(base.z, dz));
        return extend(id, state, state.codec, state.codec, true);
    }

    private static double delta(double base, double amount) {
        int steps = (short) (amount * 4096);
        return steps == 0 ? base : (Math.round(base * 4096) + steps) / 4096.0;
    }

    private static Vector3d teleport(Vector3d base, Vector3d offset, RelativeFlag flags) {
        return new Vector3d(flags.has(RelativeFlag.X) ? base.x + offset.x : offset.x,
                flags.has(RelativeFlag.Y) ? base.y + offset.y : offset.y,
                flags.has(RelativeFlag.Z) ? base.z + offset.z : offset.z);
    }

    private State extend(int id, State state, Vector3d min, Vector3d max, boolean uniqueDestination) {
        state.destination = uniqueDestination ? new Destination(min) : null;
        state.settled = false;
        state.min = new Vector3d(Math.min(state.min.x, min.x), Math.min(state.min.y, min.y), Math.min(state.min.z, min.z));
        state.max = new Vector3d(Math.max(state.max.x, max.x), Math.max(state.max.y, max.y), Math.max(state.max.z, max.z));
        if (!touchesDisplacement(state)) return state;
        players.remove(id);
        return null;
    }

    private void trackTickState(MovementReceipts receipts, boolean frozen) {
        long[] change = new long[1];
        receipts.packetWritten(() -> {
            runningSince = Long.MAX_VALUE;
            change[0] = ++tickControl;
        }, receipt -> {
            if (!frozen && change[0] == tickControl) runningSince = tick;
        });
    }

    private void view(int x, int z, int newRadius) {
        centerX = x;
        centerZ = z;
        radius = newRadius;
        viewKnown = true;
        tickingColumns.keySet().removeIf((long column) -> !inView((int) (column >> 32), (int) column));
    }

    private boolean inView(int x, int z) {
        return viewKnown && Math.abs((long) centerX - x) <= radius && Math.abs((long) centerZ - z) <= radius;
    }

    /** A full column starts remote ticks only if the client accepted it into its view. */
    ColumnReceipt columnWritten(int x, int z, boolean loaded) {
        long key = CompensatedWorld.chunkPositionToLong(x, z);
        if (!loaded || !inView(x, z)) {
            tickingColumns.remove(key);
            return null;
        }
        var receipt = new ColumnReceipt();
        tickingColumns.put(key, receipt);
        return receipt;
    }

    void columnConfirmed(ColumnReceipt column) {
        if (column != null) column.confirmedAt = tick;
    }

    public void finishClientTick() {
        tick++;
    }

    private State moving(int id) {
        var state = players.get(id);
        if (state != null) settle(state);
        return state;
    }

    private void settle(State state) {
        var destination = state.destination;
        if (!state.confirmed || destination == null) return;
        long cutoff = tick - SETTLE_TICKS;
        if (runningSince > cutoff || destination.confirmedAt > cutoff) return;
        var min = state.min;
        var max = state.max;
        int x0 = (int) Math.floor(min.x - MARGIN) >> 4, x1 = (int) Math.floor(max.x + MARGIN) >> 4;
        int z0 = (int) Math.floor(min.z - MARGIN) >> 4, z1 = (int) Math.floor(max.z + MARGIN) >> 4;
        if ((long) (x1 - x0 + 1) * (z1 - z0 + 1) > POSITION_BUDGET) return;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                var column = tickingColumns.get(CompensatedWorld.chunkPositionToLong(x, z));
                if (column == null || column.confirmedAt > cutoff) return;
            }
        }
        var p = destination.position;
        // The last native lerp is a + (b - a). Only assert equality when the subtraction is exact.
        if (exactLanding(min.x, max.x, p.x) && exactLanding(min.y, max.y, p.y) && exactLanding(min.z, max.z, p.z)) {
            state.min = state.max = p;
        } else {
            state.min = p.subtract(new Vector3d(MARGIN, MARGIN, MARGIN));
            state.max = p.add(new Vector3d(MARGIN, MARGIN, MARGIN));
        }
        state.destination = null;
        state.settled = true;
    }

    private static boolean exactLanding(double min, double max, double target) {
        if (target == 0) return true;
        if (target < 0) return exactLanding(-max, -min, -target);
        return min >= target * .5 && max <= target * 2;
    }

    /** A block animation can leave a player displaced after its source has disappeared. */
    public void recordDisplacementColumn(int x, int z) {
        if (unknownDisplacement) return;
        boolean added = false;
        // A piston can move up to twelve blocks in a chain. Include the moved shapes and player width.
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++)
                added |= displacement.add(CompensatedWorld.chunkPositionToLong(x + dx, z + dz));
        }
        if (displacement.size() > DISPLACEMENT_COLUMNS) invalidateDisplacement();
        else if (added) players.values().removeIf(this::touchesDisplacement);
    }

    public void invalidateDisplacement() {
        unknownDisplacement = true;
        sentPlayers.clear();
        displacement.clear();
        players.clear();
    }

    private boolean touchesDisplacement(State state) {
        var min = state.min;
        var max = state.max;
        if (!(bounded(min) && bounded(max))) return true;
        if (displacement.isEmpty()) return false;
        int x0 = (int) Math.floor(min.x - MARGIN) >> 4, x1 = (int) Math.floor(max.x + MARGIN) >> 4;
        int z0 = (int) Math.floor(min.z - MARGIN) >> 4, z1 = (int) Math.floor(max.z + MARGIN) >> 4;
        if ((long) (x1 - x0 + 1) * (z1 - z0 + 1) > POSITION_BUDGET) return true;
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++)
                if (displacement.contains(CompensatedWorld.chunkPositionToLong(x, z))) return true;
        return false;
    }

    private static boolean bounded(Vector3d p) {
        return Math.abs(p.x) <= 30_000_000 && Math.abs(p.y) <= 30_000_000 && Math.abs(p.z) <= 30_000_000;
    }

    public Bounds bounds(int id, UUID uuid) {
        var state = moving(id);
        if (state == null || !state.confirmed || !state.uuid.equals(uuid)) return null;
        var min = state.min;
        var max = state.max;
        int scale = state.defaultScale ? 1 : 16;
        double half = .6f * scale / 2 + MARGIN;
        double height = 1.8f * scale + MARGIN;
        var bounds = new SimpleCollisionBox(min.x - half, min.y - MARGIN, min.z - half,
                max.x + half, max.y + height, max.z + half);
        return new Bounds(bounds, state.defaultScale && min.equals(max) ? min : null, state.pose.confirmed);
    }

    public void beginWorld() {
        sentPlayers.clear();
        players.clear();
        displacement.clear();
        tickingColumns.clear();
        centerX = centerZ = 0;
        radius = 5;
        viewKnown = false;
        runningSince = tick;
        unknownDisplacement = false;
    }
}
