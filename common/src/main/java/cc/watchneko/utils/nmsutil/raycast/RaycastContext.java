package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementFrame;
import cc.watchneko.utils.enums.Pose;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.math.LegacyFastMath;
import cc.watchneko.utils.math.OptifineFastMath;
import cc.watchneko.utils.math.VanillaMath;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.util.Vector3d;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static cc.watchneko.utils.nmsutil.raycast.RaycastCompleteness.*;

/** Inputs from one observation, resolved before the next prediction or packet. */
public record RaycastContext(Profile profile, Frame frame, InteractionHand hand, StateType heldItem,
                             double range, double blockRange, List<Look> looks,
                             List<RaySegment> candidates, Set<RaycastCompleteness> incomplete) {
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

        public boolean nativeModern() {
            return translation == Translation.SAME_PROTOCOL
                    && (client == ClientVersion.V_1_21_4 && server == ServerVersion.V_1_21_4
                    || client == ClientVersion.V_1_21_5 && server == ServerVersion.V_1_21_5);
        }

        public boolean supportedClient() {
            return client.isNewerThanOrEquals(ClientVersion.V_1_8)
                    && client.isOlderThanOrEquals(ClientVersion.getLatest());
        }

        Set<RaycastCompleteness> incomplete() {
            if (supportedClient()) return Set.of();
            return Set.of(UNKNOWN_PROFILE, UNKNOWN_SHAPE_BOUNDS);
        }

        boolean usesModernSelection() {
            return usesModernSelection(client);
        }

        static boolean usesModernSelection(ClientVersion client) {
            return client.isNewerThanOrEquals(ClientVersion.V_1_21_4);
        }

        boolean usesLegacyCrosshair() {
            return client == ClientVersion.V_1_8;
        }
    }

    public record Frame(long order, long tick, long rotation, int transaction, boolean positionReported,
                        boolean canSkipTicks, double movementThreshold, boolean inVehicle,
                        boolean teleport, boolean duplicate, boolean sneaking, boolean vanillaMath, MovementFrame movement) {
        public static Frame of(PlayerData player) {
            var state = player.packetStateData;
            var movement = player.movementSimulation.currentFrame();
            var previous = player.movementSimulation.lastResult();
            if (movement == null && previous != null && previous.frame().tick() + 1 == player.movementSimulation.tick())
                movement = previous.frame();
            return new Frame(state.inboundOrder, player.movementSimulation.tick(), player.rotationSequence.position(),
                    player.getLastTransactionReceived(), state.didLastMovementIncludePosition, player.canSkipTicks(),
                    player.getMovementThreshold(), player.inVehicle(), state.lastPacketWasTeleport
                        || !player.getSetbackTeleportUtil().pendingTeleports.isEmpty(),
                    state.lastPacketWasOnePointSeventeenDuplicate, player.isSneaking, player.isVanillaMath(),
                    movement);
        }
    }

    public record Look(float yaw, float pitch) {
        boolean finite() {
            return Float.isFinite(yaw) && Float.isFinite(pitch);
        }
    }

    public record Turn(Frame frame, ClientVersion client, Look look) {
        public static Turn fromMovement(PlayerData player, boolean hasLook, float yaw, float pitch) {
            if (!hasLook || yaw == player.xRot && pitch == player.yRot) return null;
            return new Turn(Frame.of(player), player.getClientVersion(), new Look(yaw, pitch));
        }
    }

    static RaycastContext capture(PlayerData player, Profile profile, InteractionHand hand, StateType heldItem, double range, double blockRange,
                                  Set<RaycastCompleteness> incomplete, Vector3d origin, double[] eyeHeights,
                                  Frame frame, List<Look> actionLooks) {
        var starts = new ArrayList<Vector3d>();
        if (profile.usesModernSelection()) {
            float scale = (float) player.compensatedEntities.self.getAttributeValue(Attributes.SCALE);
            if (player.isInBed || player.lastInBed) starts.add(origin.add(0, Pose.SLEEPING.eyeHeight, 0));
            for (double eye : modernEyeHeights(player.pose, scale)) starts.add(origin.add(0, eye, 0));
        } else {
            starts.add(origin.add(0, player.getEyeHeight(), 0));
            for (double eye : eyeHeights) starts.add(origin.add(0, eye, 0));
        }
        var current = new Look(player.xRot, player.yRot);
        var looks = actionLooks != null ? List.copyOf(actionLooks)
                : profile.action() == Action.CROSSHAIR ? List.of(current)
                : historicalLooks(profile.client(), current, new Look(player.lastXRot, player.lastYRot));
        var reasons = EnumSet.noneOf(RaycastCompleteness.class);
        reasons.addAll(profile.incomplete());
        reasons.addAll(incomplete);
        if (profile.action() != Action.CROSSHAIR && looks.stream().noneMatch(Look::finite))
            reasons.add(ACTION_LOOK_UNOBSERVED);
        if (!player.cameraEntity.isSelf() || player.isInBed || player.lastInBed || player.compensatedEntities.self.isDead
                || player.getSetbackTeleportUtil().shouldBlockMovement() || !player.pendingRotations.isEmpty()
                || player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(1))
            reasons.add(TIME_OR_ORIGIN_INCOMPLETE);
        if (player.movementReceipts.hasPendingPickAttributes()) reasons.add(PENDING_ATTRIBUTES);
        if (profile.usesModernSelection() && (!player.movementSimulation.isUnified() || frame.tick() == 0
                || player.packetStateData.didSendMovementBeforeTickEnd || !player.packetStateData.lastClaimedPosition.equals(origin)
                || !frame.vanillaMath() || player.user.getClientVersion() == null || frame.movement() == null
                || !frame.movement().to().equals(origin) || frame.movement().vehicle()
                || frame.positionReported() != frame.movement().reportedPosition())) reasons.add(TIME_OR_ORIGIN_INCOMPLETE);
        return new RaycastContext(profile, frame, hand, heldItem, range, blockRange, looks,
                rays(profile.client(), frame.vanillaMath(), starts.stream().distinct().toList(), Math.max(range, blockRange), looks),
                reasons);
    }

    static double[] modernEyeHeights(Pose pose, float scale) {
        float current = pose == Pose.DYING ? Pose.STANDING.eyeHeight
                : pose == Pose.SLEEPING ? Pose.SLEEPING.eyeHeight : pose.eyeHeight * scale;
        return new double[]{current, Pose.STANDING.eyeHeight * scale, Pose.CROUCHING.eyeHeight * scale,
                Pose.SWIMMING.eyeHeight * scale};
    }

    RaySegment atRange(RaySegment ray, double limit) {
        double maximum = Math.max(range, blockRange);
        return limit == maximum ? ray : new RaySegment(ray.start(), ray.pointAt(limit / maximum));
    }

    RaycastContext withReason(RaycastCompleteness reason) {
        var reasons = EnumSet.of(reason);
        reasons.addAll(incomplete);
        return new RaycastContext(profile, frame, hand, heldItem, range, blockRange, looks, candidates, reasons);
    }

    RaycastContext withAdditionalRays(List<RaySegment> extra) {
        if (extra.isEmpty()) return this;
        var all = new ArrayList<RaySegment>(candidates.size() + extra.size());
        all.addAll(candidates);
        all.addAll(extra);
        return new RaycastContext(profile, frame, hand, heldItem, range, blockRange, looks, all, incomplete);
    }

    static Look lerpLook(Look from, Look to, double t) {
        float yaw = from.yaw() + (float) (GrimMath.wrapAngleTo180(to.yaw() - from.yaw()) * t);
        float pitch = from.pitch() + (float) ((to.pitch() - from.pitch()) * t);
        return new Look(yaw, pitch);
    }

    RaycastContext withFollowingLook(Frame boundary, ClientVersion client, Look look) {
        if (client != profile.client() || look == null || !look.finite()
                || boundary.order() <= frame.order() || boundary.tick() != frame.tick()
                || !profile.usesLegacyCrosshair() && boundary.transaction() != frame.transaction()
                || boundary.teleport() || boundary.duplicate() || boundary.inVehicle()
                || frame.teleport() || frame.duplicate() || frame.inVehicle()) return this;

        if (!profile.supportedClient()) return this;
        // The packet can be ordered on either side of a turn in the same client tick.
        // Keep both observed directions as candidates; a match on either one is sufficient.
        var replayLooks = new ArrayList<>(looks);
        var replayRays = new ArrayList<>(candidates);
        if (!looks.contains(look)) {
            var starts = candidates.stream().map(RaySegment::start).distinct().toList();
            var additional = rays(client, frame.vanillaMath(), starts, Math.max(range, blockRange), List.of(look));
            if (additional.isEmpty()) return this;
            replayLooks.add(look);
            replayRays.addAll(additional);
        }
        if (profile.usesModernSelection() && (!frame.vanillaMath() || !boundary.vanillaMath())) return this;
        var reasons = EnumSet.noneOf(RaycastCompleteness.class);
        reasons.addAll(incomplete);
        reasons.remove(ACTION_LOOK_UNOBSERVED);
        return new RaycastContext(profile, frame, hand, heldItem, range, blockRange, replayLooks, replayRays, reasons);
    }

    static List<Look> historicalLooks(ClientVersion version, Look current, Look previous) {
        var looks = new ArrayList<Look>(3);
        looks.add(current);
        if (version.isNewerThanOrEquals(ClientVersion.V_1_8) && previous.finite() && !previous.equals(current))
            looks.add(previous);
        return looks;
    }

    static List<RaySegment> rays(ClientVersion client, boolean vanillaMath, List<Vector3d> starts, double range, List<Look> looks) {
        List<RaySegment> rays = new ArrayList<>(starts.size() * looks.size());
        for (var look : looks) {
            if (!look.finite()) continue;
            var delta = direction(client, vanillaMath, look).multiply(range);
            for (var start : starts) rays.add(new RaySegment(start, start.add(delta)));
        }
        return rays;
    }

    static Vector3d direction(ClientVersion client, boolean vanillaMath, Look look) {
        boolean legacyFormula = client.isOlderThanOrEquals(ClientVersion.V_1_12_2);
        boolean legacyFastMath = client.isOlderThan(ClientVersion.V_1_8);
        float yaw = GrimMath.radians(-look.yaw());
        float pitch = GrimMath.radians(legacyFormula ? -look.pitch() : look.pitch());
        if (legacyFormula) yaw -= (float) Math.PI;
        float horizontal = trigCos(pitch, vanillaMath, legacyFastMath);
        float vertical = trigSin(pitch, vanillaMath, legacyFastMath);
        if (legacyFormula) {
            horizontal = -horizontal;
        } else {
            vertical = -vertical;
        }
        return new Vector3d(trigSin(yaw, vanillaMath, legacyFastMath) * horizontal, vertical,
                trigCos(yaw, vanillaMath, legacyFastMath) * horizontal);
    }

    private static float trigSin(float angle, boolean vanillaMath, boolean legacyFastMath) {
        return vanillaMath ? VanillaMath.sin(angle) : legacyFastMath ? LegacyFastMath.sin(angle) : OptifineFastMath.sin(angle);
    }

    private static float trigCos(float angle, boolean vanillaMath, boolean legacyFastMath) {
        return vanillaMath ? VanillaMath.cos(angle) : legacyFastMath ? LegacyFastMath.cos(angle) : OptifineFastMath.cos(angle);
    }

    double positionAllowance() {
        return !frame.positionReported() || frame.canSkipTicks() ? frame.movementThreshold() : 0;
    }

    public RaycastContext {
        looks = List.copyOf(looks);
        candidates = List.copyOf(candidates);
        var reasons = EnumSet.noneOf(RaycastCompleteness.class);
        reasons.addAll(incomplete);
        if (!frame.positionReported()) reasons.add(UNREPORTED_POSITION);
        if (candidates.isEmpty() || frame.inVehicle()
                || frame.teleport() || frame.duplicate()) reasons.add(TIME_OR_ORIGIN_INCOMPLETE);
        incomplete = Set.copyOf(reasons);
    }
}
