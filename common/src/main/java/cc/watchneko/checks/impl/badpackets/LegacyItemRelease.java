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
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;

@CheckData(name = "LegacyItemRelease", description = "Repeated item releases from a known idle state", setback = -1)
public final class LegacyItemRelease extends Check implements PacketCheck {
    private static final int REQUIRED_IDLE_TICKS = 5;
    private volatile boolean configEnabled = true;
    private boolean appliedEnabled = true;
    private long lastTeleport;
    private boolean possibleUse;
    private int idleTicks;
    private int unmatchedReleases;
    private long tick;
    private long lastUnmatched;

    public LegacyItemRelease(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        configEnabled = config.getBooleanElse("LegacyItemRelease.enabled", true);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        boolean enabled = configEnabled;
        if (!enabled || !isEnabled() || player.disableGrim || isExemptPermission()
                || player.getClientVersion().isNewerThan(ClientVersion.V_1_8)
                || PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_9)
                || player.gamemode != GameMode.SURVIVAL && player.gamemode != GameMode.ADVENTURE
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
            tick++;
            if (player.packetStateData.isSlowedByUsingItem()) {
                possibleUse = true;
                unmatchedReleases = 0;
            }
            if (!possibleUse && idleTicks < REQUIRED_IDLE_TICKS) idleTicks++;
        } else if (type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT || type == PacketType.Play.Client.USE_ITEM) {
            // A legacy interaction can start item use even if the compensated stack is stale.
            possibleUse = true;
            unmatchedReleases = 0;
        } else if (type == PacketType.Play.Client.HELD_ITEM_CHANGE || type == PacketType.Play.Client.CLICK_WINDOW
                || type == PacketType.Play.Client.CLOSE_WINDOW || type == PacketType.Play.Client.CLIENT_STATUS) {
            reset();
        } else if (type == PacketType.Play.Client.PLAYER_DIGGING
                && new WrapperPlayClientPlayerDigging(event).getAction() == DiggingAction.RELEASE_USE_ITEM) {
            if (possibleUse) {
                possibleUse = false;
                idleTicks = REQUIRED_IDLE_TICKS;
                return;
            }
            if (idleTicks < REQUIRED_IDLE_TICKS) return;
            if (tick - lastUnmatched > 20) unmatchedReleases = 0;
            lastUnmatched = tick;
            if (++unmatchedReleases >= 3) {
                unmatchedReleases = 0;
                flagAndAlert("repeated release while idle");
            }
        }
    }

    private void reset() {
        possibleUse = false;
        idleTicks = 0;
        unmatchedReleases = 0;
    }
}
