package cc.watchneko.checks.impl.combat;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity.InteractAction;

public final class EntityActionProcessor extends Check implements PacketCheck {
    static final boolean SHADOW_LOG = Boolean.getBoolean("watchneko.raycast-shadow-log");
    private final Reach reach;
    private final Hitboxes hitboxes;
    private final EntityRayCast rayCast;

    public EntityActionProcessor(PlayerData player, Reach reach, Hitboxes hitboxes, EntityRayCast rayCast) {
        super(player);
        this.reach = reach;
        this.hitboxes = hitboxes;
        this.rayCast = rayCast;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled()) return;
        var type = event.getPacketType();
        reach.advance(type);
        hitboxes.advance(type);

        InteractionHand hand = InteractionHand.MAIN_HAND;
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
        } else return;

        // Collect all cancellation requests before changing the event or counting a dropped packet.
        boolean cancel = false;
        if (action == InteractAction.ATTACK) {
            cancel = reach.onAttack(id);
            cancel |= hitboxes.onAttack(id);
        }
        cancel |= rayCast.onAction(id, action, hand);
        if (cancel) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
    }
}
