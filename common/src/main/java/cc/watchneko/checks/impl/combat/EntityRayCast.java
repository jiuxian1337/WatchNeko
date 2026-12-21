package cc.watchneko.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.dragon.PacketEntityEnderDragonPart;
import cc.watchneko.utils.nmsutil.InteractVisibilityUtil;
import cc.watchneko.utils.nmsutil.InteractVisibilityUtil.Visibility;
import cc.watchneko.utils.nmsutil.ReachUtils;
import cc.watchneko.utils.nmsutil.WorldRayTrace;
import cc.watchneko.utils.nmsutil.raycast.EntityRay;
import cc.watchneko.utils.nmsutil.raycast.RaySegment;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext.Action;
import cc.watchneko.utils.nmsutil.raycast.RotationRaycast.Verdict;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity.InteractAction;

import java.util.ArrayList;
import java.util.Set;

@CheckData(name = "EntityRayCast", description = "Entity attack and interaction geometry", decay = 0.05)
public final class EntityRayCast extends Check {
    private int cancelVL;

    public EntityRayCast(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        cancelVL = config.getIntElse(getConfigName() + ".cancelvl", 0);
    }

    boolean onAction(int id, InteractAction action, InteractionHand hand) {
        if (!isDetectionEnabled() || player.packetStateData.lastPacketWasTeleport || player.inVehicle()
                || player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return false;
        boolean attack = action == InteractAction.ATTACK;
        var entity = player.compensatedEntities.getEntity(id);
        if (entity == null || entity == player.compensatedEntities.self || entity instanceof PacketEntityEnderDragonPart
                || entity.isDead || entity.riding != null || !entity.canHit() || entity.type == EntityTypes.INTERACTION) return false;

        var profile = RaycastContext.Profile.of(player, attack ? Action.ENTITY_ATTACK : Action.ENTITY_INTERACT);
        var boxes = new ArrayList<SimpleCollisionBox>(4);
        if (!entity.collectMovementBoxes(boxes)) {
            if (EntityActionProcessor.SHADOW_LOG) LogUtil.info("Raycast actionId=" + player.packetStateData.inboundOrder
                    + " profile=" + profile + " entity=" + id + " result=UNKNOWN incomplete=ENTITY_CANDIDATES_INCOMPLETE");
            return false;
        }
        var envelope = entity.getPossibleCollisionBoxes();
        boolean interpolated = !boxes.get(0).sameBounds(envelope);
        if (interpolated) boxes.add(envelope);
        // Attack visibility uses unexpanded boxes; right-click visibility uses the interaction border.
        Visibility visibility = attack ? InteractVisibilityUtil.entityVisibility(player, boxes) : Visibility.UNKNOWN;
        for (var box : boxes) ReachUtils.expandInteractionBox(player, box);
        if (!attack) visibility = InteractVisibilityUtil.entityVisibility(player, boxes);

        double range = player.compensatedEntities.self.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE);
        var origin = new Vector3d(player.x, player.y, player.z);
        var eyes = player.getPossibleEyeHeights();
        double distance = Double.POSITIVE_INFINITY;
        for (var box : boxes) distance = Math.min(distance, ReachUtils.getMinReachToBox(origin, eyes, box));
        boolean far = eyes.length > 0 && distance > range;
        Verdict hit = Verdict.UNKNOWN;
        if (EntityActionProcessor.SHADOW_LOG || profile.incomplete().isEmpty()) {
            var held = player.inventory.getItemInHand(hand).getType().getPlacedType();
            var context = RaycastContext.capture(player, profile, held, range, Set.of());
            var scratch = new RaySegment.Scratch();
            if (interpolated) boxes.remove(boxes.size() - 1);
            hit = EntityRay.evaluate(context.candidates(), boxes, interpolated ? envelope : null, scratch,
                    ray -> WorldRayTrace.traceSelectionSegment(player, held, ray, scratch));
            if (!context.incomplete().isEmpty()) hit = hit.merge(Verdict.UNKNOWN);
            if (EntityActionProcessor.SHADOW_LOG) LogUtil.info("Raycast actionId=" + context.frame().order() + " profile=" + profile
                    + " entity=" + id + " result=" + hit + " distance=" + distance + " range=" + range
                    + " visibility=" + visibility + " incomplete=" + context.incomplete());
        }
        if (far || visibility == Visibility.OCCLUDED || hit == Verdict.DEFINITE_MISS) {
            return flagAndAlert("action=" + action + ", entity=" + id + ", type=" + entity.type.getName().getKey()
                    + ", far=" + far + ", visibility=" + visibility + ", hit=" + hit)
                    && cancelVL >= 0 && violations >= cancelVL && shouldModifyPackets();
        }
        if (visibility == Visibility.VISIBLE) reward();
        return false;
    }
}
