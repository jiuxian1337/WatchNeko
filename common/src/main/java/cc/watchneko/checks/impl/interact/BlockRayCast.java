package cc.watchneko.checks.impl.interact;

import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.BlockPlaceCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementBlockShapes;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.collisions.datatypes.ComplexCollisionBox;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.nmsutil.InteractVisibilityUtil;
import cc.watchneko.utils.nmsutil.InteractVisibilityUtil.Visibility;
import cc.watchneko.utils.nmsutil.raycast.BlockGeometry;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext.Action;
import cc.watchneko.utils.nmsutil.raycast.RotationRaycast;
import cc.watchneko.utils.nmsutil.raycast.RotationRaycast.Verdict;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.defaulttags.BlockTags;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.HashSet;
import java.util.Set;

@CheckData(name = "BlockRayCast", description = "Block placement, interaction and digging geometry", decay = 0.05)
public final class BlockRayCast extends BlockPlaceCheck {
    private static final Set<StateType> SKIP_PLACE_FACE = new HashSet<>();
    static {
        SKIP_PLACE_FACE.addAll(BlockTags.FENCES.getStates());
        SKIP_PLACE_FACE.addAll(BlockTags.WALLS.getStates());
        SKIP_PLACE_FACE.addAll(BlockTags.DOORS.getStates());
        SKIP_PLACE_FACE.addAll(BlockTags.STAIRS.getStates());
        SKIP_PLACE_FACE.addAll(Set.of(StateTypes.LECTERN, StateTypes.CHEST, StateTypes.TRAPPED_CHEST,
                StateTypes.CHORUS_PLANT, StateTypes.KELP, StateTypes.KELP_PLANT, StateTypes.TWISTING_VINES,
                StateTypes.TWISTING_VINES_PLANT, StateTypes.WEEPING_VINES, StateTypes.WEEPING_VINES_PLANT, StateTypes.REDSTONE_WIRE));
    }

    private final SimpleCollisionBox[] boxes = new SimpleCollisionBox[ComplexCollisionBox.DEFAULT_MAX_COLLISION_BOX_SIZE];
    private double placeBuffer, breakBuffer;
    private BlockBreak start;

    public BlockRayCast(PlayerData player) {
        super(player);
    }

    private boolean active() {
        return isDetectionEnabled() && player.gamemode != GameMode.SPECTATOR && !player.inVehicle();
    }

    @Override
    public void onBlockPlace(BlockPlace place) {
        if (!active() || place.isCancelled()) return;
        boolean scaffold = place.material == StateTypes.SCAFFOLDING;
        StateType held = place.itemStack.getType().getPlacedType();
        if (!scaffold) {
            place.rotation = RotationRaycast.capture(player, Action.BLOCK_PLACE, held, place.position, place.getFace(), place.sequence);
        }
        BlockGeometry geometry = scaffold ? BlockGeometry.UNKNOWN : geometry(place.position, place.getFace(), held, false, true);
        if (check("place", place.position, place.getFace(), geometry, visibility(place.position, place.getFace()),
                placeBuffer > 0 && missed(place.rotation), place::resync)) place.rotation = null;
    }

    @Override
    public void onBlockBreak(BlockBreak dig) {
        var previous = start;
        start = null;
        if (!active() || dig.isCancelled() || dig.action == DiggingAction.CANCELLED_DIGGING) return;
        boolean experimental = player.isExperimentalChecks() && !player.packetStateData.lastPacketWasTeleport
                && !player.getSetbackTeleportUtil().shouldBlockMovement() && player.getSetbackTeleportUtil().pendingTeleports.isEmpty();
        StateType held = player.inventory.getHeldItem().getType().getPlacedType();
        if (dig.action == DiggingAction.FINISHED_DIGGING) {
            // The finish packet does not establish a new click or a new camera direction.
            if (experimental && previous != null && !previous.isCancelled() && previous.position.equals(dig.position)
                    && previous.block.getGlobalId() == dig.block.getGlobalId()) {
                check(dig.action.name(), dig.position, dig.face, geometry(dig.position, null, held, true, true),
                        Visibility.UNKNOWN, false, dig::cancel);
            }
            return;
        }
        if (experimental) {
            dig.rotation = RotationRaycast.capture(player, Action.BLOCK_BREAK, held, dig.position, dig.face, dig.sequence);
        }
        BlockGeometry geometry = geometry(dig.position, dig.face, held, true, experimental);
        if (check(dig.action.name(), dig.position, dig.face, geometry, visibility(dig.position, dig.face),
                breakBuffer > 0 && missed(dig.rotation), dig::cancel)) {
            dig.rotation = null;
        } else if (experimental) start = dig;
    }

    private static boolean missed(RotationRaycast ray) {
        return ray != null && ray.received() == Verdict.DEFINITE_MISS;
    }

    private Visibility visibility(Vector3i pos, BlockFace face) {
        return player.gamemode == GameMode.ADVENTURE ? Visibility.UNKNOWN : InteractVisibilityUtil.blockVisibility(player, pos, face);
    }

    private boolean check(String action, Vector3i pos, BlockFace face, BlockGeometry geometry, Visibility visibility, boolean miss, Runnable cancel) {
        if (visibility == Visibility.UNKNOWN) return false;
        if (!geometry.far() && !geometry.hidden() && !miss && visibility != Visibility.OCCLUDED) {
            if (visibility == Visibility.VISIBLE && geometry.known()) reward();
            return false;
        }
        if (flagAndAlert("action=" + action + ", pos=" + pos + ", face=" + face + ", far=" + geometry.far()
                + ", hidden=" + geometry.hidden() + ", miss=" + miss + ", visibility=" + visibility) && shouldModifyPackets() && shouldCancel()) cancel.run();
        return true;
    }

    private BlockGeometry geometry(Vector3i pos, BlockFace face, StateType held, boolean digging, boolean checkRange) {
        return player.compensatedWorld.withRayRead(read -> {
            var block = player.compensatedWorld.getBlock(pos);
            if (read.getFailure() != null) return BlockGeometry.UNKNOWN;
            int count = MovementBlockShapes.interaction(player, held, block, pos.x, pos.y, pos.z).downCast(boxes);
            if (read.getFailure() != null) return BlockGeometry.UNKNOWN;
            boolean checkFace = face != null && (digging ? block.getType() != StateTypes.REDSTONE_WIRE : !SKIP_PLACE_FACE.contains(block.getType()));
            double range = checkRange ? player.compensatedEntities.self.getAttributeValue(Attributes.BLOCK_INTERACTION_RANGE) : Double.POSITIVE_INFINITY;
            return BlockGeometry.evaluate(new Vector3d(player.x, player.y, player.z), player.getPossibleEyeHeights(),
                    player.getMovementThreshold(), !player.packetStateData.didLastMovementIncludePosition || player.canSkipTicks(),
                    pos, checkFace ? face : null, boxes, count, range, digging);
        });
    }

    @Override
    public void onPostFlyingBlockPlace(BlockPlace place) {
        if (active() && place.rotation != null) placeBuffer = replay(place.rotation, placeBuffer);
    }

    @Override
    public void onPostFlyingBlockBreak(BlockBreak dig) {
        if (active() && player.isExperimentalChecks() && dig.rotation != null) breakBuffer = replay(dig.rotation, breakBuffer);
    }

    private double replay(RotationRaycast ray, double current) {
        return switch (ray.replay(player)) {
            case DEFINITE_MISS -> flagAndAlert("post, action=" + ray.context().profile().action()) ? 1 : current;
            case DEFINITE_HIT -> Math.max(0, current - 0.1);
            default -> current;
        };
    }
}
