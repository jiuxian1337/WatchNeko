package cc.watchneko.checks.impl.combat;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.nmsutil.raycast.Raycast;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext;
import cc.watchneko.utils.nmsutil.raycast.RaycastDecision;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext.Action;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity.InteractAction;

import java.util.ArrayDeque;

public final class EntityActionProcessor extends Check implements PacketCheck {
    private static final int MAX_PENDING_RAYCASTS = 32;
    private final Reach reach;
    private final Hitboxes hitboxes;
    private final EntityRayCast rayCast;
    private final ArrayDeque<PendingRaycast> pending = new ArrayDeque<>();

    private record PendingRaycast(int id, String entityType, InteractAction action, Raycast.EntityEvidence evidence) {}

    public EntityActionProcessor(PlayerData player, Reach reach, Hitboxes hitboxes, EntityRayCast rayCast) {
        super(player);
        this.reach = reach;
        this.hitboxes = hitboxes;
        this.rayCast = rayCast;
    }

    public void clearRaycasts() {
        pending.clear();
        reach.clearPendingAttacks();
        hitboxes.clearPendingAttacks();
    }

    public void finishRaycasts(RaycastContext.Turn turn) {
        boolean canCheck = !player.compensatedWorld.isReplacingWorld()
                && (turn == null || !player.packetStateData.lastPacketWasOnePointSeventeenDuplicate);
        reach.finishPendingAttacks(canCheck, turn);
        hitboxes.finishPendingAttacks(canCheck, turn);
        if (pending.isEmpty()) return;
        if (player.compensatedWorld.isReplacingWorld()) {
            pending.clear();
            return;
        }
        PendingRaycast action;
        while ((action = pending.poll()) != null) {
            var result = action.evidence().resolve(turn);
            if (result.definiteMatch() || result.definiteFailure())
                rayCast.onAction(action.id(), action.entityType(), action.action(), result, true);
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled()) return;
        var type = event.getPacketType();

        InteractionHand hand = InteractionHand.MAIN_HAND;
        Vector3d declaredPoint = null;
        int id;
        InteractAction action;
        if (type == PacketType.Play.Client.ATTACK) {
            id = new WrapperPlayClientAttack(event).getEntityId();
            action = InteractAction.ATTACK;
        } else if (type == PacketType.Play.Client.INTERACT_ENTITY) {
            var packet = new WrapperPlayClientInteractEntity(event);
            id = packet.getEntityId();
            action = packet.getAction();
            if (action != InteractAction.ATTACK) hand = packet.getHand();
            if (action == InteractAction.INTERACT_AT) declaredPoint = packet.getLocation();
        } else return;

        // Collect all cancellation requests before changing the event or counting a dropped packet.
        var entity = player.compensatedEntities.getEntity(id);
        boolean attack = action == InteractAction.ATTACK;
        boolean evaluateRaycast = rayCast.appliesTo(entity);
        boolean blockAttack = attack && evaluateRaycast && rayCast.blocksAttacks();
        boolean cancel = false;
        if (!attack && !evaluateRaycast) return;
        var frame = Raycast.EntityFrame.capture(player, entity);
        Action kind = attack ? Action.ENTITY_ATTACK : Action.ENTITY_INTERACT;
        var evidence = evaluateRaycast ? Raycast.captureEntity(player, frame, id, kind, hand, declaredPoint) : null;
        if (attack) {
            cancel |= reach.onAttack(id, frame);
            cancel |= hitboxes.onAttack(id, frame);
        }
        if (evidence != null) {
            String entityType = entity.type.getName().getKey();
            RaycastDecision received = evidence.received();
            boolean defer = evidence.canReplay() && !received.definiteMatch();
            if (!(defer && received.definiteFailure()))
                cancel |= rayCast.onAction(id, entityType, action, received, false);
            if (defer) {
                if (pending.size() < MAX_PENDING_RAYCASTS)
                    pending.addLast(new PendingRaycast(id, entityType, action, evidence));
            }
        }
        if (blockAttack && rayCast.blocksAttacks()) cancel = true;
        if (cancel) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
    }
}
