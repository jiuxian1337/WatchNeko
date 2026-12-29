package cc.watchneko.checks.impl.interact;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.BlockPlaceCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.nmsutil.raycast.Raycast;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext;
import cc.watchneko.utils.nmsutil.raycast.RaycastDecision;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayDeque;

@CheckData(name = "BlockRayCast", description = "Block placement, interaction and digging geometry", decay = 0.05)
public final class BlockRayCast extends BlockPlaceCheck {
    private static final int MAX_PENDING_RAYCASTS = 32;
    private record Pending(String action, Vector3i position, BlockFace face, int sequence, InteractionHand hand, Raycast.BlockEvidence evidence) {}

    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private BlockBreak start;
    private Vector3i interruptedDig;
    private InteractionHand cancelNextPlaceHand;
    private long startTeleport;

    public BlockRayCast(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        cancelVL = config.getIntElse(getConfigName() + ".cancelvl", 0);
    }

    private boolean active() {
        return isDetectionEnabled() && player.gamemode != GameMode.SPECTATOR
                && !player.inVehicle() && !player.compensatedWorld.isReplacingWorld();
    }

    public void onWorldChange() {
        start = null;
        interruptedDig = null;
        cancelNextPlaceHand = null;
        clearPendingRaycasts();
    }

    public void clearPendingRaycasts() {
        cancelNextPlaceHand = null;
        pending.clear();
    }

    public void finishRaycasts(RaycastContext.Turn turn) {
        if (!active()) {
            pending.clear();
            return;
        }
        while (!pending.isEmpty()) {
            Pending action = pending.removeFirst();
            var result = action.evidence().resolve(turn);
            if (isDebug()) Raycast.log(action.evidence(), result, "post");
            if (result.definiteFailure()) {
                if (flagAndAlert(message(action.action(), action.position(), action.face(), result))
                        && shouldModifyPackets() && shouldCancel()) {
                    if (action.action().equals(DiggingAction.START_DIGGING.name())) {
                        interruptedDig = action.position();
                        start = null;
                        player.resyncPosition(interruptedDig, action.sequence());
                    } else {
                        cancelNextPlaceHand = action.hand();
                    }
                }
            } else {
                if (result.definiteMatch()) reward();
                if (action.action().equals(DiggingAction.START_DIGGING.name())
                        && action.position().equals(interruptedDig)) interruptedDig = null;
            }
        }
    }

    @Override
    public void onBlockPlace(BlockPlace place) {
        if (!active() || place.isCancelled() || place.raycastEvidence == null) return;
        if (cancelNextPlaceHand == place.hand) {
            cancelNextPlaceHand = null;
            place.resync();
            return;
        }
        RaycastDecision decision = place.raycastEvidence.result();
        if (isDebug()) Raycast.log(place.raycastEvidence);
        if (place.raycastEvidence.canReplay() && !decision.definiteMatch()) {
            defer(new Pending("place", place.position, place.getFace(), place.sequence, place.hand, place.raycastEvidence));
        } else if (decision.definiteFailure()) {
            if (flagAndAlert(message("place", place.position, place.getFace(), decision))
                    && shouldModifyPackets() && shouldCancel()) {
                place.resync();
            }
        } else if (decision.definiteMatch()) {
            reward();
        }
    }

    @Override
    public void onBlockBreak(BlockBreak dig) {
        if (dig.action == DiggingAction.FINISHED_DIGGING && dig.position.equals(interruptedDig)) {
            interruptedDig = null;
            dig.cancel();
            return;
        }
        if (dig.action == DiggingAction.START_DIGGING && !dig.position.equals(interruptedDig)) interruptedDig = null;
        BlockBreak previous = start;
        start = null;
        if (dig.action == DiggingAction.FINISHED_DIGGING) {
            if (!dig.isCancelled() && previous != null && !previous.isCancelled() && previous.raycastEvidence != null
                    && startTeleport == player.lastServerTeleport
                    && previous.position.equals(dig.position)
                    && previous.block != null && dig.block != null
                    && previous.block.getGlobalId() == dig.block.getGlobalId()) {
                dig.raycastEvidence = previous.raycastEvidence;
            }
            return;
        }
        if (dig.isCancelled() || dig.action == DiggingAction.CANCELLED_DIGGING || dig.raycastEvidence == null) return;

        if (active()) {
            if (dig.raycastEvidence.canReplay() && !dig.raycastEvidence.received().definiteMatch()) {
                defer(new Pending(dig.action.name(), dig.position, dig.face, dig.sequence, null, dig.raycastEvidence));
            } else {
                evaluateBreak(dig, dig.raycastEvidence.received());
            }
        }
        if (!dig.isCancelled()) {
            start = dig;
            startTeleport = player.lastServerTeleport;
        }
    }

    private void evaluateBreak(BlockBreak dig, RaycastDecision decision) {
        if (decision.definiteFailure()) {
            if (flagAndAlert(message(dig.action.name(), dig.position, dig.face, decision))
                    && shouldModifyPackets() && shouldCancel()) {
                dig.cancel();
            }
        } else {
            if (decision.definiteMatch()) reward();
            if (dig.action == DiggingAction.START_DIGGING && dig.position.equals(interruptedDig)) interruptedDig = null;
        }
    }

    private void defer(Pending action) {
        if (pending.size() < MAX_PENDING_RAYCASTS) pending.addLast(action);
    }

    private String message(String action, Vector3i position, BlockFace face, RaycastDecision decision) {
        return "action=" + action + ", pos=" + position + ", face=" + face + ", result=" + decision.result()
                + ", incomplete=" + decision.incomplete();
    }

}
