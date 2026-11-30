package cc.watchneko.checks.impl.scaffolding;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.math.MathUtil;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.ReachUtils;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.potion.PotionTypes;
import com.github.retrooper.packetevents.protocol.world.BlockFace;

import java.util.ArrayDeque;
import java.util.LinkedList;
import java.util.List;

@CheckData(
        name = "ScaffoldB",
        configName = "ScaffoldB",
        decay = 0.0,
        description = ""
)
public final class ScaffoldB extends ScaffoldCheck {
    private static final double MAX_ANGLE = Math.toRadians(90.0D);

    private final List<String> tags = new LinkedList<>();
    private final ArrayDeque<Integer> placeTicks = new ArrayDeque<>();
    private final ArrayDeque<PendingPlacement> pendingPlacements = new ArrayDeque<>();

    private boolean scaffoldAngle;
    private boolean scaffoldTime;
    private int scaffoldTimeAvg;
    private boolean scaffoldSprint;
    private boolean scaffoldRotate;
    private int scaffoldRotateDiff;
    private boolean scaffoldToolSwitch;

    private int sneakTime;
    private int sprintTime;
    private boolean hasSprinted;
    private int currentTick;
    private int jumpPhase;
    private int followingPlacementEvidence;
    private int lastFollowingPlacementTick;

    public ScaffoldB(PlayerData player) {
        super(player);
    }

    private static boolean isHorizontal(BlockFace face) {
        return face == BlockFace.NORTH || face == BlockFace.SOUTH || face == BlockFace.WEST || face == BlockFace.EAST;
    }

    private static double getAngle(Vector3dm a, Vector3dm b) {
        final double denominator = a.length() * b.length();
        if (denominator <= 0.0D) {
            return 0.0D;
        }

        final double cosine = GrimMath.clamp(a.dot(b) / denominator, -1.0D, 1.0D);
        return Math.acos(cosine);
    }

    @Override
    public void onBlockPlace(final BlockPlace place) {
        if (!isDetectionEnabled() || !place.isBlock || place.isCancelled()) {
            return;
        }

        final int serverTick = WatchNekoAPI.INSTANCE.getTickManager().currentTick;
        processPendingPlacements(serverTick);
        currentTick = serverTick;

        if (player.isSneaking) {
            sneakTime = currentTick;
        }

        final BlockFace placedFace = getPlacedFace(place);
        if (isScaffoldPlacement(place, placedFace)) {
            if (!continuesBridge(place, currentTick)) placeTicks.clear();
            if (check(place, placedFace)) {
                mitigate();
            } else {
                violations *= 0.98D;
            }
        }
        tags.clear();
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || event.isCancelled()) return;
        if (player.packetStateData.lastPacketWasTeleport || player.vehicleData.wasVehicleSwitch) {
            pendingPlacements.clear();
            placeTicks.clear();
            followingPlacementEvidence = 0;
            hasSprinted = false;
            return;
        }
        final int serverTick = WatchNekoAPI.INSTANCE.getTickManager().currentTick;
        processPendingPlacements(serverTick);
        currentTick = serverTick;

        if (!isTickPacketIncludingNonMovement(event.getPacketType())) {
            return;
        }

        if (player.isSprinting) {
            sprintTime = currentTick;
            hasSprinted = true;
        } else if (player.isSneaking) {
            sneakTime = currentTick;
        }

        if (player.packetStateData.packetPlayerOnGround) {
            jumpPhase = 0;
        } else {
            jumpPhase = Math.min(jumpPhase + 1, 20);
        }
    }

    @Override
    public void onReload(ConfigManager config) {
        super.onReload(config);
        scaffoldAngle = config.getBooleanElse("ScaffoldB.angle", true);
        scaffoldTime = config.getBooleanElse("ScaffoldB.time.active", true);
        scaffoldTimeAvg = config.getIntElse("ScaffoldB.time.average", 2);
        scaffoldSprint = config.getBooleanElse("ScaffoldB.sprint", true);
        scaffoldRotate = config.getBooleanElse("ScaffoldB.rotate.active", true);
        scaffoldRotateDiff = config.getIntElse("ScaffoldB.rotate.difference", 90);
        scaffoldToolSwitch = config.getBooleanElse("ScaffoldB.tool-switch", true);
        if (pendingPlacements != null) pendingPlacements.clear();
        if (placeTicks != null) placeTicks.clear();
        followingPlacementEvidence = 0;
    }

    private boolean check(BlockPlace place, BlockFace placedFace) {
        if (scaffoldAngle) {
            final Vector3dm placedVector = new Vector3dm(placedFace.getModX(), placedFace.getModY(), placedFace.getModZ());
            final Vector3dm look = ReachUtils.getLook(player, player.xRot, player.yRot);
            final double placedAngle = getAngle(look, placedVector);

            if (placedAngle > MAX_ANGLE) {
                tags.add("Angle");
            }
        }

        if (scaffoldTime
                && !place.isCancelled()
                && Math.abs(player.yRot) > 70.0F
                && (currentTick - sneakTime) > 3
                && player.compensatedEntities.getPotionLevelForPlayer(PotionTypes.SPEED).isEmpty()) {
            placeTicks.addLast(currentTick);
            if (placeTicks.size() > 20) placeTicks.removeFirst();
            if (placeTicks.size() > 2) {
                final double avg = (currentTick - placeTicks.getFirst()) / (placeTicks.size() - 1.0);
                if (avg < scaffoldTimeAvg) {
                    tags.add("Time");
                } else {
                    placeTicks.clear();
                }
            }
        }

        final long sprintDiff = currentTick - sprintTime;
        final double yDistance = player.y - player.lastY;
        if (scaffoldSprint && hasSprinted
                && Math.abs(player.yRot) > 70.0F
                && sprintDiff < 8
                && yDistance < 0.1D
                && jumpPhase < 4) {
            tags.add("Sprint");
        }

        if (scaffoldRotate || scaffoldToolSwitch) {
            if (pendingPlacements.size() == 32) pendingPlacements.removeFirst();
            pendingPlacements.addLast(new PendingPlacement(
                    currentTick,
                    player.xRot,
                    player.packetStateData.lastSlotSelected,
                    player.lastServerTeleport
            ));
        }

        return !tags.isEmpty() && flagAndAlert("tags=" + String.join("+", tags));
    }

    private void processPendingPlacements(int serverTick) {
        if (serverTick == currentTick) {
            return;
        }

        while (!pendingPlacements.isEmpty() && pendingPlacements.peekFirst().tick != serverTick) {
            final PendingPlacement pending = pendingPlacements.pollFirst();
            if (serverTick - pending.tick != 1 || pending.teleport != player.lastServerTeleport
                    || player.packetStateData.horseInteractCausedForcedRotation) continue;
            if (pending.tick == lastFollowingPlacementTick) continue;
            if (pending.tick - lastFollowingPlacementTick > 20) followingPlacementEvidence = 0;
            lastFollowingPlacementTick = pending.tick;

            final float diff = Math.abs(MathUtil.getAngleDifference(pending.yaw, player.xRot));
            boolean rotate = scaffoldRotate && diff > scaffoldRotateDiff;
            boolean switched = scaffoldToolSwitch && pending.slot != player.packetStateData.lastSlotSelected;
            if (rotate || switched) {
                followingPlacementEvidence += rotate && switched ? 2 : 1;
                if (followingPlacementEvidence >= 2) {
                    String reasons = rotate && switched ? "Rotate+ToolSwitch" : rotate ? "Rotate" : "ToolSwitch";
                    if (flagAndAlert("tags=" + reasons)) mitigate();
                    followingPlacementEvidence = 0;
                }
            } else {
                followingPlacementEvidence = 0;
            }
        }
    }

    private void mitigate() {
        if (shouldCancel()) {
            cancel();
            player.mitigateDamage();
        }
    }

    boolean isBridgePlacement(BlockPlace place) {
        return place.isBlock && isScaffoldPlacement(place, getPlacedFace(place));
    }

    private boolean isScaffoldPlacement(BlockPlace place, BlockFace placedFace) {
        if (placedFace == null) {
            return false;
        }

        final double yDelta = player.y - place.getPlacedBlockPos().getY();
        return isHorizontal(placedFace)
                && yDelta < 2.0D
                && yDelta >= 1.0D
                && place.material.isSolid()
                && new Vector3dm(player.x, player.y, player.z).distance(new Vector3dm(
                place.getPlacedBlockPos().getX(),
                place.getPlacedBlockPos().getY(),
                place.getPlacedBlockPos().getZ()
        )) < 2.0D;
    }

    private BlockFace getPlacedFace(BlockPlace place) {
        if (place.replaceClicked || place.getFace() == BlockFace.OTHER) {
            return null;
        }
        return place.getFace().getOppositeFace();
    }

    private record PendingPlacement(int tick, float yaw, int slot, long teleport) {
    }
}
