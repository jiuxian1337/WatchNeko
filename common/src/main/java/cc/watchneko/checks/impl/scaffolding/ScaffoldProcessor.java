package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.checks.type.BlockPlaceCheck;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.latency.CompensatedWorld;
import cc.watchneko.utils.math.MathUtil;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.potion.PotionTypes;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

public final class ScaffoldProcessor extends BlockPlaceCheck {
    private final Placements placements = new Placements();
    private final Map<ScaffoldCheck, Long> placementCancellations = new HashMap<>();
    private long cancellationTeleport;
    private UUID placementWorld;
    private long lastTeleport;
    private long lastPlacementRotation;

    public ScaffoldProcessor(PlayerData player) {
        super(player);
    }

    public void cancelPlacements(ScaffoldCheck source, long durationMillis) {
        clearCancelledPlacementsAfterTeleport();
        placementCancellations.put(source, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMillis));
    }

    @Override
    public void onBlockPlace(BlockPlace place) {
        if (placementCancellations.isEmpty() || !place.isBlock || place.position.y >= player.y) return;
        clearCancelledPlacementsAfterTeleport();
        long now = System.nanoTime();
        placementCancellations.entrySet().removeIf(entry -> now - entry.getValue() >= 0 || !entry.getKey().shouldModifyPackets());
        if (!placementCancellations.isEmpty()) {
            place.resync();
        }
    }

    private void clearCancelledPlacementsAfterTeleport() {
        if (cancellationTeleport != player.lastServerTeleport) {
            cancellationTeleport = player.lastServerTeleport;
            placementCancellations.clear();
        }
    }

    private boolean tracksConfirmedPlacements() {
        return player.checkManager.getCheck(ScaffoldE.class).isTracking()
                || player.checkManager.getCheck(ScaffoldF.class).isTracking()
                || player.checkManager.getCheck(ScaffoldG.class).isTracking();
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled() || !isTickPacket(event.getPacketType())) {
            return;
        }
        ScaffoldE sneak = player.checkManager.getCheck(ScaffoldE.class);
        ScaffoldG jitter = player.checkManager.getCheck(ScaffoldG.class);
        boolean trackSneak = sneak.isTracking();
        boolean trackJitter = jitter.isTracking();
        if (!trackSneak) sneak.reset();
        if (!trackJitter) jitter.reset();
        if ((trackSneak || trackJitter) && updatePlacementContext()) {
            long now = System.nanoTime();
            if (trackSneak) sneak.onClientTick(now);
            jitter.expire(now);
        }
    }

    public void onPlaceRequest(BlockPlace place) {
        if (!place.isBlock || !updatePlacementContext()) {
            return;
        }
        long now = System.nanoTime();
        Vector3i placed = place.getPlacedBlockPos();
        ScaffoldG jitter = player.checkManager.getCheck(ScaffoldG.class);
        boolean bridge = player.checkManager.getBlockPlaceCheck(ScaffoldB.class).isBridgePlacement(place);
        boolean candidate = jitter.isBridgePlacement(place, placed);
        boolean overGap = (bridge || candidate) && Placement.isOverGap(place.position, placed, this::isKnownAir);
        ScaffoldG.Snapshot snapshot = jitter.onRequest(placed, now, candidate && overGap);
        if (!bridge || !overGap) {
            // Keep the coordinates so a retry can invalidate an older request for the same block.
            placements.add(new Placement(place.position, placed, now, false, false, 0, null, snapshot));
            return;
        }

        boolean grounded = player.onGround && player.lastOnGround && !player.isSneaking
                && player.isTickingReliablyFor(3) && player.compensatedEntities.getPotionLevelForPlayer(PotionTypes.SPEED).isEmpty();
        long rotation = player.rotationSequence.position();
        float turn = 0;
        if (rotation != lastPlacementRotation) {
            turn = Math.abs(MathUtil.getAngleDifference(player.xRot, player.lastXRot)) + Math.abs(player.yRot - player.lastYRot);
        }
        lastPlacementRotation = rotation;
        ScaffoldE.Sneak sneak = player.checkManager.getCheck(ScaffoldE.class).sneakAtPlacement(now);
        placements.add(new Placement(place.position, placed, now, true, grounded, turn, sneak, snapshot));
    }

    public void onPlaceConfirmed(UUID world, Vector3i support, Vector3i placed, long now) {
        if (!updatePlacementContext() || !placementWorld.equals(world)) {
            return;
        }
        Placement confirmed = placements.confirm(support, placed, now);
        ScaffoldE sneak = player.checkManager.getCheck(ScaffoldE.class);
        ScaffoldF chain = player.checkManager.getCheck(ScaffoldF.class);
        player.checkManager.getCheck(ScaffoldG.class).onPlaceConfirmed(confirmed);
        if (confirmed == null || !confirmed.standardBridge()) {
            sneak.breakChain();
            chain.reset();
            return;
        }
        sneak.onPlaceConfirmed(confirmed);
        chain.onPlaceConfirmed(confirmed);
    }

    private boolean isKnownAir(Vector3i position) {
        CompensatedWorld world = player.compensatedWorld;
        if (position.y < world.getMinHeight()) {
            return true;
        }
        int state = world.getServerSentBlockId(position.x, position.y, position.z);
        return state >= 0 && WrappedBlockState.getByGlobalId(CompensatedWorld.blockVersion, state).getType().isAir()
                && world.getBlock(position).getType().isAir();
    }

    private boolean updatePlacementContext() {
        if (!tracksConfirmedPlacements() || player.disableGrim || player.inVehicle()
                || player.isFlying || player.isGliding || player.gamemode != GameMode.SURVIVAL
                || player.packetStateData.lastPacketWasTeleport || player.getSetbackTeleportUtil().shouldBlockMovement()) {
            if (placementWorld != null) {
                resetPlacements();
                placementWorld = null;
            }
            return false;
        }
        UUID world = player.getWorldUID();
        if (world == null || !world.equals(placementWorld) || lastTeleport != player.lastServerTeleport) {
            resetPlacements();
            placementWorld = world;
            lastTeleport = player.lastServerTeleport;
        }
        return world != null;
    }

    private void resetPlacements() {
        placements.clear();
        lastPlacementRotation = player.rotationSequence.position();
        player.checkManager.getCheck(ScaffoldE.class).reset();
        player.checkManager.getCheck(ScaffoldF.class).reset();
        player.checkManager.getCheck(ScaffoldG.class).reset();
    }

    record Placement(Vector3i support, Vector3i placed, long nanos, boolean standardBridge,
                     boolean grounded, float turn, ScaffoldE.Sneak sneak, ScaffoldG.Snapshot rotation) {
        static boolean isOverGap(Vector3i support, Vector3i placed, Predicate<Vector3i> isAir) {
            Vector3i below = placed.add(0, -1, 0);
            if (!isAir.test(below) || !isAir.test(below.add(0, -1, 0))) {
                return false;
            }

            // The clicked block is the bridge anchor. Check the terrain alongside the new block.
            int sideX = placed.z - support.z;
            int sideZ = support.x - placed.x;
            Vector3i left = placed.add(sideX, 0, sideZ);
            Vector3i right = placed.add(-sideX, 0, -sideZ);
            return isAir.test(left) && isAir.test(right)
                    && isAir.test(left.add(0, -1, 0)) && isAir.test(right.add(0, -1, 0));
        }
    }

    static final class Placements {
        private static final long MAX_CONFIRMATION_AGE = TimeUnit.MILLISECONDS.toNanos(750);
        private final ArrayDeque<Placement> requests = new ArrayDeque<>();

        void add(Placement request) {
            discardExpired(request.nanos());
            if (requests.size() == 32) {
                requests.removeFirst();
            }
            requests.addLast(request);
        }

        Placement confirm(Vector3i support, Vector3i placed, long now) {
            discardExpired(now);
            Placement confirmed = null;
            boolean ambiguous = false;
            for (Iterator<Placement> iterator = requests.iterator(); iterator.hasNext(); ) {
                Placement request = iterator.next();
                if (now - request.nanos() < 0) break;
                if (request.support().equals(support) && request.placed().equals(placed)) {
                    iterator.remove();
                    ambiguous |= confirmed != null;
                    confirmed = request;
                }
            }
            return ambiguous ? null : confirmed;
        }

        private void discardExpired(long now) {
            while (!requests.isEmpty() && now - requests.peekFirst().nanos() > MAX_CONFIRMATION_AGE) {
                requests.removeFirst();
            }
        }

        void clear() {
            requests.clear();
        }
    }
}
