package cc.watchneko.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.data.packetentity.dragon.PacketEntityEnderDragonPart;
import cc.watchneko.utils.nmsutil.raycast.Raycast;
import cc.watchneko.utils.nmsutil.raycast.RaycastDecision;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity.InteractAction;


@CheckData(name = "EntityRayCast", description = "Entity attack and interaction geometry", decay = 0.05)
public final class EntityRayCast extends Check {
    private int cancelVL;
    private boolean blockAttacks;

    public EntityRayCast(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        cancelVL = config.getIntElse(getConfigName() + ".cancelvl", 0);
    }

    boolean appliesTo(PacketEntity entity) {
        if (!isDetectionEnabled() || player.packetStateData.lastPacketWasTeleport || player.inVehicle()
                || player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return false;
        return entity != null && entity != player.compensatedEntities.self && !(entity instanceof PacketEntityEnderDragonPart)
                && !entity.isDead && entity.riding == null && entity.canHit();
    }

    boolean blocksAttacks() {
        return blockAttacks && cancelVL >= 0 && violations >= cancelVL && shouldModifyPackets();
    }

    boolean onAction(int id, String entityType, InteractAction action, RaycastDecision decision, boolean post) {
        if (Raycast.SHADOW_LOG) LogUtil.info("Raycast actionId=" + decision.actionOrdinal() + " action="
                + decision.context().profile().action() + " phase=" + (post ? "post" : "receive")
                + " entity=" + id + " result=" + decision.result() + " outcomes=" + decision.outcomes()
                + " incomplete=" + decision.incomplete() + " metrics=" + decision.metrics());
        if (!isDetectionEnabled() || !decision.incomplete().isEmpty()) return false;
        if (decision.definiteFailure()) {
            if (!flagAndAlert("action=" + action + ", entity=" + id + ", type=" + entityType
                    + ", result=" + decision.result())
                    || cancelVL < 0 || violations < cancelVL || !shouldModifyPackets()) return false;
            if (post && action == InteractAction.ATTACK) {
                blockAttacks = true;
                player.mitigateDamage(250);
                return false;
            }
            if (post) return false;
            return true;
        }
        if (decision.result() == RaycastDecision.Result.MATCH) {
            if (action == InteractAction.ATTACK) blockAttacks = false;
            reward();
        }
        return false;
    }
}
