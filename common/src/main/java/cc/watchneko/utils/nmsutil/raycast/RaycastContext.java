package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static cc.watchneko.utils.nmsutil.raycast.RaycastCompleteness.*;

/** Inputs from one observation, resolved before the next prediction or packet. */
public record RaycastContext(Profile profile, Frame frame, StateType heldItem, List<RaySegment> candidates,
                             Set<RaycastCompleteness> incomplete) {
    public enum Action { BLOCK_PLACE, BLOCK_BREAK, CROSSHAIR }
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
                        boolean canSkipTicks, boolean teleport, boolean duplicate, boolean sneaking, boolean vanillaMath) {
        public static Frame of(PlayerData player) {
            var state = player.packetStateData;
            return new Frame(state.inboundOrder, player.movementSimulation.tick(), player.rotationSequence.position(),
                    player.getLastTransactionReceived(), state.didLastMovementIncludePosition, player.canSkipTicks(),
                    state.lastPacketWasTeleport, state.lastPacketWasOnePointSeventeenDuplicate, player.isSneaking, player.isVanillaMath());
        }
    }

    public RaycastContext {
        candidates = List.copyOf(candidates);
        var reasons = EnumSet.noneOf(RaycastCompleteness.class);
        reasons.addAll(profile.incomplete());
        reasons.addAll(incomplete);
        if (candidates.isEmpty()) reasons.add(TIME_OR_ORIGIN_INCOMPLETE);
        incomplete = Set.copyOf(reasons);
    }
}
