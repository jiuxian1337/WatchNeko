package cc.watchneko.checks.impl.autoclicker;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.Locale;

@CheckData(name = "AutoclickerD", description = "Repeated starts and cancellations on the same block", setback = -1)
public final class AutoclickerD extends Check implements PacketCheck {
    private static final int WINDOW_SIZE = 24;
    private volatile boolean configEnabled = true;
    private boolean appliedEnabled = true;
    private long lastTeleport;

    private Vector3i position;
    private int blockState;
    private long startNanos;
    private long tick;
    private long swingTick = -1;
    private long abortTick;
    private boolean aborted;
    private boolean swung;
    private int intervals;
    private int silent;
    private int matchingWindows;
    private double sum;

    public AutoclickerD(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        configEnabled = config.getBooleanElse("AutoclickerD.enabled", true);
    }

    public boolean isConfiguredEnabled() {
        return configEnabled && isEnabled();
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!updateContext() || event.isCancelled()) return;
        var type = event.getPacketType();
        if (isTickPacket(type)) {
            tick++;
        } else if (CombatPackets.isMainHandSwing(event)) {
            swingTick = tick;
            if (position != null && (!aborted || abortTick == tick)) swung = true;
        } else if (type == PacketType.Play.Client.HELD_ITEM_CHANGE || type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || type == PacketType.Play.Client.USE_ITEM || type == PacketType.Play.Client.CLICK_WINDOW
                || CombatPackets.attackTarget(event) >= 0) {
            resetMining();
        }
    }

    public void onDig(BlockBreak block, boolean accepted, boolean nonInstant, long now) {
        if (!updateContext()) return;
        if (!accepted || !player.isTickingReliablyFor(3)) {
            resetMining();
            return;
        }
        int state = block.block.getGlobalId();
        switch (block.action) {
            case START_DIGGING -> {
                if (!nonInstant) {
                    resetMining();
                    return;
                }
                double interval = (now - startNanos) / 1_000_000.0;
                if (aborted && block.position.equals(position) && state == blockState && interval >= 20 && interval <= 250) {
                    sample(interval, !swung && abortTick < tick);
                } else {
                    resetMining();
                }
                position = block.position;
                blockState = state;
                startNanos = now;
                swung = swingTick == tick;
                aborted = false;
            }
            case CANCELLED_DIGGING -> {
                if (position == null || aborted || !position.equals(block.position) || blockState != state) {
                    resetMining();
                    return;
                }
                aborted = true;
                abortTick = tick;
            }
            case FINISHED_DIGGING -> resetMining();
            default -> {}
        }
    }

    private void sample(double interval, boolean missingSwing) {
        if (missingSwing) silent++;
        sum += interval;
        if (++intervals < WINDOW_SIZE) return;
        double mean = sum / intervals;
        int silentCount = silent;
        clearWindow();
        if (mean > 120 || silentCount < WINDOW_SIZE - 2) {
            matchingWindows = 0;
            return;
        }
        if (++matchingWindows < 2) return;
        matchingWindows = 0;
        flagAndAlert(String.format(Locale.ROOT, "missing-swings, mean=%.1fms, silent=%d", mean, silentCount));
    }

    private boolean updateContext() {
        boolean enabled = configEnabled;
        if (enabled != appliedEnabled || lastTeleport != player.lastServerTeleport) {
            appliedEnabled = enabled;
            lastTeleport = player.lastServerTeleport;
            resetMining();
        }
        if (!isConfiguredEnabled() || player.disableGrim || isExemptPermission() || player.gamemode != GameMode.SURVIVAL
                || player.inVehicle() || player.packetStateData.lastPacketWasTeleport) {
            resetMining();
            return false;
        }
        return true;
    }

    private void resetMining() {
        position = null;
        aborted = false;
        matchingWindows = 0;
        clearWindow();
    }

    private void clearWindow() {
        intervals = 0;
        silent = 0;
        sum = 0;
    }
}
