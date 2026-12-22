package cc.watchneko.checks.impl.interact;

import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.BlockPlaceCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.nmsutil.raycast.Raycast;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext;
import cc.watchneko.utils.nmsutil.raycast.RaycastDecision;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayDeque;

@CheckData(name = "BlockRayCast", description = "Block placement, interaction and digging geometry", decay = 0.05)
public final class BlockRayCast extends BlockPlaceCheck {
    private static final int MAX_PENDING_RAYCASTS = 32;
    private record Pending(String action, Vector3i position, BlockFace face, Raycast.BlockEvidence evidence) {}

    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private BlockBreak start;
    private long startTeleport;

    public BlockRayCast(PlayerData player) {
        super(player);
    }

    private boolean active() {
        return isDetectionEnabled() && player.gamemode != GameMode.SPECTATOR
                && !player.inVehicle() && !player.compensatedWorld.isReplacingWorld();
    }

    public void onWorldChange() {
        start = null;
        clearPendingRaycasts();
    }

    public void clearPendingRaycasts() {
        pending.clear();
    }

    public void onLookBoundary(RaycastContext.Frame boundary, ClientVersion client, RaycastContext.Look look) {
        if (!active()) {
            pending.clear();
            return;
        }
        while (!pending.isEmpty()) {
            Pending action = pending.removeFirst();
            var result = look == null ? action.evidence().received() : action.evidence().replay(boundary, client, look);
            if (Raycast.SHADOW_LOG && result != null) Raycast.log(action.evidence(), result, "post");
            evaluatePending(action, result);
        }
    }

    private void finishPending(Raycast.BlockEvidence evidence, RaycastDecision replay) {
        if (evidence == null) return;
        var iterator = pending.iterator();
        while (iterator.hasNext()) {
            Pending action = iterator.next();
            if (action.evidence() == evidence) {
                iterator.remove();
                evaluatePending(action, replay == null ? evidence.received() : replay);
                return;
            }
        }
    }

    @Override
    public void onBlockPlace(BlockPlace place) {
        if (!active() || place.isCancelled() || place.raycastEvidence == null) return;
        RaycastDecision decision = place.raycastEvidence.received();
        if (Raycast.SHADOW_LOG) Raycast.log(place.raycastEvidence);
        if (place.raycastEvidence.canReplay() && !decision.definiteMatch()) {
            defer(new Pending("place", place.position, place.getFace(), place.raycastEvidence));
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
        BlockBreak previous = start;
        start = null;
        if (dig.action == DiggingAction.FINISHED_DIGGING) {
            if (!dig.isCancelled() && previous != null && !previous.isCancelled() && previous.raycastEvidence != null
                    && startTeleport == player.lastServerTeleport
                    && previous.position.equals(dig.position)
                    && previous.block != null && dig.block != null
                    && previous.block.getGlobalId() == dig.block.getGlobalId()) {
                dig.raycastEvidence = previous.raycastEvidence;
                dig.raycastReplay = previous.raycastReplay;
            }
            return;
        }
        if (dig.isCancelled() || dig.action == DiggingAction.CANCELLED_DIGGING || dig.raycastEvidence == null) return;

        if (active()) {
            if (dig.raycastEvidence.canReplay() && !dig.raycastEvidence.received().definiteMatch()) {
                defer(new Pending(dig.action.name(), dig.position, dig.face, dig.raycastEvidence));
            } else {
                evaluateBreak(dig, dig.raycastEvidence.received());
            }
        }
        if (!dig.isCancelled()) {
            start = dig;
            startTeleport = player.lastServerTeleport;
        }
    }

    @Override
    public void onPostFlyingBlockPlace(BlockPlace place) {
        finishPending(place.raycastEvidence, place.raycastReplay);
    }

    @Override
    public void onPostFlyingBlockBreak(BlockBreak dig) {
        if (dig.action == DiggingAction.START_DIGGING) finishPending(dig.raycastEvidence, dig.raycastReplay);
    }

    private void evaluatePending(Pending action, RaycastDecision result) {
        if (result == null || !active()) return;
        if (result.definiteFailure()) flagAndAlert(message(action.action(), action.position(), action.face(), result));
        else if (result.definiteMatch()) reward();
    }

    private void evaluateBreak(BlockBreak dig, RaycastDecision decision) {
        if (decision == null) return;
        if (decision.definiteFailure()) {
            if (flagAndAlert(message(dig.action.name(), dig.position, dig.face, decision))
                    && shouldModifyPackets() && shouldCancel()) {
                dig.cancel();
            }
        } else if (decision.definiteMatch()) {
            reward();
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
