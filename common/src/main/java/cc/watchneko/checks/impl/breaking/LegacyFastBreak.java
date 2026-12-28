package cc.watchneko.checks.impl.breaking;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.util.Vector3i;

@CheckData(name = "LegacyFastBreak", description = "Repeated same-tick completion of non-instant legacy block breaks", setback = -1)
public final class LegacyFastBreak extends Check implements PacketCheck {
    private volatile boolean configEnabled = true;
    private boolean appliedEnabled = true;
    private long lastTeleport;
    private Vector3i started;
    private long tick;
    private long startTick;
    private int sameTickFinishes;

    public LegacyFastBreak(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        configEnabled = config.getBooleanElse("LegacyFastBreak.enabled", true);
    }

    public boolean isConfiguredEnabled() {
        return configEnabled && isEnabled();
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!updateContext() || event.isCancelled()) return;
        if (isTickPacket(event.getPacketType())) {
            tick++;
        } else if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            reset();
        }
    }

    public void onDig(BlockBreak block, boolean accepted, boolean nonInstant) {
        if (!updateContext()) return;
        if (!accepted) {
            reset();
            return;
        }
        switch (block.action) {
            case START_DIGGING -> {
                if (!nonInstant) {
                    reset();
                    return;
                }
                if (!block.position.equals(started)) {
                    started = block.position;
                    startTick = tick;
                }
            }
            case FINISHED_DIGGING -> {
                if (!nonInstant || !block.position.equals(started)) {
                    reset();
                    return;
                }
                started = null;
                sameTickFinishes = tick == startTick ? sameTickFinishes + 1 : Math.max(0, sameTickFinishes - 1);
                if (sameTickFinishes >= 3) {
                    sameTickFinishes = 0;
                    flagAndAlert("started and finished in the same tick");
                }
            }
            default -> reset();
        }
    }

    private boolean updateContext() {
        boolean enabled = configEnabled;
        if (enabled != appliedEnabled || lastTeleport != player.lastServerTeleport) {
            appliedEnabled = enabled;
            lastTeleport = player.lastServerTeleport;
            reset();
        }
        if (!isConfiguredEnabled() || player.disableGrim || isExemptPermission()
                || player.getClientVersion().isNewerThan(ClientVersion.V_1_8)
                || player.getClientVersion() != PacketEvents.getAPI().getServerManager().getVersion().toClientVersion()
                || player.gamemode != GameMode.SURVIVAL
                || player.inVehicle() || player.packetStateData.lastPacketWasTeleport
                || player.getSetbackTeleportUtil().shouldBlockMovement()) {
            reset();
            return false;
        }
        return true;
    }

    private void reset() {
        started = null;
        sameTickFinishes = 0;
    }
}
