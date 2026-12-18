package cc.watchneko.checks.impl.crash;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;

import java.util.concurrent.TimeUnit;

abstract class ExperimentalCrashCheck extends Check implements PacketCheck {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private Long lastPolicyReport;

    ExperimentalCrashCheck(PlayerData player) {
        super(player);
    }

    final boolean active() {
        return isDetectionEnabled();
    }

    @Override
    public final void onPacketReceive(PacketReceiveEvent event) {
        if (active() && !event.isCancelled()) checkPacket(event);
    }

    abstract void checkPacket(PacketReceiveEvent event);

    final boolean reject(PacketReceiveEvent event, String reason) {
        if (!flagAndAlert(reason) || !shouldModifyPackets()) return false;
        event.setCancelled(true);
        player.onPacketCancel();
        return true;
    }

    final boolean limit(PacketReceiveEvent event, RateWindow window, long now, int cost, String reason) {
        return window.overLimit(now, cost) && restrict(event, reason, now);
    }

    final boolean restrict(PacketReceiveEvent event, String reason) {
        return restrict(event, reason, System.nanoTime());
    }

    private boolean restrict(PacketReceiveEvent event, String reason, long now) {
        if (!restrict(reason, now)) return false;
        event.setCancelled(true);
        return true;
    }

    final boolean restrict(String reason, long now) {
        boolean discard = shouldModifyPackets();
        if (lastPolicyReport == null || now - lastPolicyReport >= SECOND) {
            lastPolicyReport = now;
            LogUtil.info(getCheckName() + (discard ? " limited a packet for " : " would limit a packet for ")
                    + player.getName() + " (" + reason + ")");
        }
        // A server limit can also apply to legal client traffic. Keep it out of violation and spam counts.
        return discard;
    }

    final int setting(ConfigManager config, String key, int fallback, int upperBound) {
        return Math.max(1, Math.min(upperBound, config.getIntElse(getConfigName() + "." + key, fallback)));
    }

    static int utf8Bytes(String text) {
        if (text == null) return 0;
        int bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= 0x7f) bytes++;
            else if (c <= 0x7ff) bytes += 2;
            else if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    static final class RateWindow {
        private final int unitsPerPeriod;
        private final long nanosPerPeriod;
        private final int burstUnits;
        private final long capacity;
        private long available;
        private long updated;
        private boolean started;
        RateWindow(int unitsPerSecond) {
            this(unitsPerSecond, SECOND, 2 * unitsPerSecond);
        }

        RateWindow(int unitsPerPeriod, long nanosPerPeriod, int burstUnits) {
            this.unitsPerPeriod = unitsPerPeriod;
            this.nanosPerPeriod = nanosPerPeriod;
            this.burstUnits = burstUnits;
            this.capacity = burstUnits * nanosPerPeriod;
            this.available = capacity;
        }

        boolean overLimit(long now, int cost) {
            if (started) {
                // Store fractional allowance as integer units of time and cap the multiplication.
                long nanosToFill = (capacity - available + unitsPerPeriod - 1) / unitsPerPeriod;
                long refillNanos = Math.min(now - updated, nanosToFill);
                available = Math.min(capacity, available + refillNanos * unitsPerPeriod);
            }
            updated = now;
            started = true;
            if (cost > burstUnits) return true;
            long requested = cost * nanosPerPeriod;
            if (requested > available) return true;
            available -= requested;
            return false;
        }
    }
}
