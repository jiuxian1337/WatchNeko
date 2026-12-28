package cc.watchneko.checks.impl.badpackets;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;

@CheckData(name = "LegacyEntityActions", description = "Repeated opposite movement actions within a legacy client tick", setback = -1)
public final class LegacyEntityActions extends Check implements PacketCheck {
    private volatile boolean configEnabled = true;
    private boolean appliedEnabled = true;
    private long lastTeleport;
    private int sprint = -1;
    private int sneak = -1;
    private boolean conflicting;
    private int suspiciousTicks;
    private int quietTicks;

    public LegacyEntityActions(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        configEnabled = config.getBooleanElse("LegacyEntityActions.enabled", true);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        boolean enabled = configEnabled;
        if (!enabled || !isEnabled() || player.disableGrim || isExemptPermission()
                || player.getClientVersion().isNewerThan(ClientVersion.V_1_8)
                || PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_9)
                || player.inVehicle() || player.packetStateData.lastPacketWasTeleport
                || player.getSetbackTeleportUtil().shouldBlockMovement()) {
            reset();
            return;
        }
        if (enabled != appliedEnabled || lastTeleport != player.lastServerTeleport) {
            appliedEnabled = enabled;
            lastTeleport = player.lastServerTeleport;
            reset();
        }
        if (event.isCancelled()) return;
        var type = event.getPacketType();
        if (isTickPacket(type)) {
            if (conflicting) {
                quietTicks = 0;
                if (++suspiciousTicks >= 3) {
                    suspiciousTicks = 0;
                    flagAndAlert("opposite sprint or sneak actions in one tick");
                }
            } else if (suspiciousTicks != 0 && ++quietTicks >= 20) {
                suspiciousTicks = 0;
            }
            sprint = -1;
            sneak = -1;
            conflicting = false;
        } else if (type == PacketType.Play.Client.ENTITY_ACTION) {
            var action = new WrapperPlayClientEntityAction(event);
            if (action.getEntityId() != player.entityID) return;
            switch (action.getAction()) {
                case START_SPRINTING -> updateSprint(1);
                case STOP_SPRINTING -> updateSprint(0);
                case START_SNEAKING -> updateSneak(1);
                case STOP_SNEAKING -> updateSneak(0);
                default -> {}
            }
        }
    }

    private void updateSprint(int next) {
        conflicting |= sprint != -1 && sprint != next;
        sprint = next;
    }

    private void updateSneak(int next) {
        conflicting |= sneak != -1 && sneak != next;
        sneak = next;
    }

    private void reset() {
        sprint = -1;
        sneak = -1;
        conflicting = false;
        suspiciousTicks = 0;
        quietTicks = 0;
    }
}
