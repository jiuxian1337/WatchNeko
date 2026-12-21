package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.nmsutil.Ray;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.util.Vector3d;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static cc.watchneko.utils.nmsutil.raycast.RaycastCompleteness.*;

/** Inputs from one observation, resolved before the next prediction or packet. */
public record RaycastContext(Profile profile, Frame frame, StateType heldItem, double range, List<RaySegment> candidates,
                             Set<RaycastCompleteness> incomplete) {
    public enum Action { BLOCK_PLACE, BLOCK_BREAK, ENTITY_ATTACK, ENTITY_INTERACT, CROSSHAIR }
    public enum Translation { SAME_PROTOCOL, TRANSLATED_TICK_END, UNKNOWN }

    public record Profile(ClientVersion client, ServerVersion server, Translation translation, Action action) {
        public static Profile of(PlayerData player, Action action) {
            ClientVersion client = player.getClientVersion();
            ServerVersion server = PacketEvents.getAPI().getServerManager().getVersion();
            Translation translation = player.movementSimulation.readsTranslatedTickEnd() ? Translation.TRANSLATED_TICK_END
                    : client.getProtocolVersion() == server.getProtocolVersion() ? Translation.SAME_PROTOCOL : Translation.UNKNOWN;
            return new Profile(client, server, translation, action);
        }

        // No cohort has passed the client replay and shape-bound checks yet.
        public Set<RaycastCompleteness> incomplete() {
            return Set.of(UNKNOWN_PROFILE, UNKNOWN_SHAPE_BOUNDS, TIME_OR_ORIGIN_INCOMPLETE);
        }
    }

    public record Frame(long order, long tick, long rotation, int transaction, boolean positionReported,
                        boolean canSkipTicks, double movementThreshold, boolean inVehicle,
                        boolean teleport, boolean duplicate, boolean sneaking, boolean vanillaMath) {
        public static Frame of(PlayerData player) {
            var state = player.packetStateData;
            return new Frame(state.inboundOrder, player.movementSimulation.tick(), player.rotationSequence.position(),
                    player.getLastTransactionReceived(), state.didLastMovementIncludePosition, player.canSkipTicks(),
                    player.getMovementThreshold(), player.inVehicle(), state.lastPacketWasTeleport, state.lastPacketWasOnePointSeventeenDuplicate, player.isSneaking, player.isVanillaMath());
        }
    }

    public static RaycastContext capture(PlayerData player, Profile profile, StateType heldItem, double range,
                                         Set<RaycastCompleteness> incomplete) {
        var starts = new ArrayList<Vector3d>();
        for (double eye : player.getPossibleEyeHeights()) starts.add(new Vector3d(player.x, player.y + eye, player.z));
        return new RaycastContext(profile, Frame.of(player), heldItem, range, looks(player, starts, range), incomplete);
    }

    RaycastContext withLatestLook(PlayerData player) {
        var starts = candidates.stream().map(RaySegment::start).distinct().toList();
        var next = Frame.of(player);
        var reasons = EnumSet.noneOf(RaycastCompleteness.class);
        reasons.addAll(incomplete);
        if (next.tick() != frame.tick() || next.transaction() != frame.transaction() || next.vanillaMath() != frame.vanillaMath())
            reasons.add(TIME_OR_ORIGIN_INCOMPLETE);
        return new RaycastContext(profile, next, heldItem, range, looks(player, starts, range), reasons);
    }

    private static List<RaySegment> looks(PlayerData player, List<Vector3d> starts, double range) {
        ClientVersion version = player.getClientVersion();
        List<RaySegment> rays = new ArrayList<>(starts.size() * 3);
        addLook(player, rays, starts, range, player.xRot, player.yRot);
        if (version.isNewerThanOrEquals(ClientVersion.V_1_8) && player.lastXRot != player.xRot)
            addLook(player, rays, starts, range, player.lastXRot, player.yRot);
        if (version.isNewerThanOrEquals(ClientVersion.V_1_9) && player.lastYRot != player.yRot)
            addLook(player, rays, starts, range, player.lastXRot, player.lastYRot);
        return rays;
    }

    private static void addLook(PlayerData player, List<RaySegment> rays, List<Vector3d> starts, double range, float yaw, float pitch) {
        var delta = Ray.calculateDirection(player, yaw, pitch).multiply(range);
        for (var start : starts) {
            rays.add(new RaySegment(start, new Vector3d(start.x + delta.getX(), start.y + delta.getY(), start.z + delta.getZ())));
        }
    }

    public RaycastContext {
        candidates = List.copyOf(candidates);
        var reasons = EnumSet.noneOf(RaycastCompleteness.class);
        reasons.addAll(profile.incomplete());
        reasons.addAll(incomplete);
        if (candidates.isEmpty() || !frame.positionReported() || frame.canSkipTicks() || frame.inVehicle()
                || frame.teleport() || frame.duplicate()) reasons.add(TIME_OR_ORIGIN_INCOMPLETE);
        incomplete = Set.copyOf(reasons);
    }
}
