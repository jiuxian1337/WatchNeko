package cc.watchneko.checks.impl.inventory;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.protocol.player.GameMode;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@CheckData(name = "ChestStealer", description = "Repeated rapid container transfers and closes", setback = -1)
public final class ChestStealer extends Check {
    private static final double MIN_PACKET_GAP_MILLIS = 8;
    private static final int MIN_DISTINCT_SLOTS = 5;
    private static final int MAX_SLOTS = 54;
    private static final int MAX_CLICKS = 64;
    private static final int REQUIRED_WINDOWS = 3;
    private static final long MAX_WINDOW_AGE = TimeUnit.SECONDS.toNanos(10);
    private static final long MAX_EVENT_DELAY = TimeUnit.SECONDS.toNanos(2);
    private static final long MAX_EVIDENCE_AGE = TimeUnit.SECONDS.toNanos(45);
    private static final double NANOS_PER_MILLI = TimeUnit.MILLISECONDS.toNanos(1);

    private volatile boolean configEnabled = true;
    private volatile boolean observing;
    private boolean appliedEnabled = true;
    private UUID world;
    private long lastTeleport;

    private Window window;
    private int suspiciousWindows;
    private long firstSuspiciousClose;

    public ChestStealer(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        configEnabled = config.getBooleanElse("ChestStealer.enabled", true);
    }

    public boolean isConfiguredEnabled() {
        return configEnabled;
    }

    public boolean isObserving() {
        return configEnabled && observing;
    }

    public void onClientClick(long sequence, Click click, long now) {
        if (!updateContext()) return;
        if (sequence <= 0) {
            resetTracking();
        } else {
            if (window == null || sequence != window.sequence) window = new Window(sequence, now);
            if (!window.invalid) {
                if (click == null || click.slot() < 0 || click.slot() >= MAX_SLOTS || window.closed
                        || now - window.startedAt > MAX_WINDOW_AGE || ++window.clicks > MAX_CLICKS) {
                    invalidateWindow();
                } else {
                    window.pending.addLast(new PendingClick(click, now));
                }
            }
        }
        observing = hasActiveWindow();
    }

    public void onClientClose(long sequence, long now) {
        if (!updateContext()) return;
        if (window != null) {
            if (sequence != window.sequence || window.closed || now - window.startedAt > MAX_WINDOW_AGE) {
                resetTracking();
            } else {
                window.closed = true;
                window.closedAt = now;
            }
        }
        observing = hasActiveWindow();
    }

    public void onServerClick(UUID eventWorld, Click click, Outcome outcome, long now) {
        if (!updateContext() || !world.equals(eventWorld)) return;
        if (hasActiveWindow() && now - window.startedAt >= 0) {
            PendingClick next = window.pending.pollFirst();
            if (next == null || !next.click().equals(click) || now - next.nanos() < 0
                    || now - next.nanos() > MAX_EVENT_DELAY || outcome == Outcome.OTHER) {
                invalidateWindow();
            } else if (outcome == Outcome.EMPTY || window.slots.get(click.slot())) {
                window.misses++;
            } else {
                if (!window.slots.isEmpty()) {
                    double gapMillis = (next.nanos() - window.lastTransfer) / NANOS_PER_MILLI;
                    // Batched inputs can make ordinary clicks look artificially short and regular.
                    if (gapMillis < MIN_PACKET_GAP_MILLIS || gapMillis > 250) {
                        invalidateWindow();
                        observing = false;
                        return;
                    }
                    window.sumMillis += gapMillis;
                    window.sumSquaredMillis += gapMillis * gapMillis;
                }
                window.slots.set(click.slot());
                window.lastTransfer = next.nanos();
            }
        }
        observing = hasActiveWindow();
    }

    public void onServerClose(UUID eventWorld, long now) {
        if (!updateContext() || !world.equals(eventWorld)) return;
        if (window == null || now - window.startedAt < 0) {
            observing = hasActiveWindow();
            return;
        }
        Window completed = window;
        window = null;
        observing = false;

        String match = completed.evaluate(now);
        if (match == null) {
            suspiciousWindows = 0;
            return;
        }
        if (suspiciousWindows == 0 || now - firstSuspiciousClose > MAX_EVIDENCE_AGE) {
            suspiciousWindows = 0;
            firstSuspiciousClose = now;
        }
        if (++suspiciousWindows < REQUIRED_WINDOWS) return;
        suspiciousWindows = 0;
        flagAndAlert(match);
    }

    private boolean hasActiveWindow() {
        return window != null && !window.invalid;
    }

    private void invalidateWindow() {
        window.invalid = true;
        window.pending.clear();
        suspiciousWindows = 0;
    }

    private void resetTracking() {
        window = null;
        suspiciousWindows = 0;
    }

    private boolean updateContext() {
        boolean enabled = configEnabled;
        UUID currentWorld = player.getWorldUID();
        if (!enabled || !isEnabled() || isExemptPermission()
                || player.disableGrim || currentWorld == null
                || (player.gamemode != GameMode.SURVIVAL && player.gamemode != GameMode.ADVENTURE)) {
            resetTracking();
            observing = false;
            return false;
        }
        if (enabled != appliedEnabled || !currentWorld.equals(world) || lastTeleport != player.lastServerTeleport) {
            resetTracking();
            observing = false;
            appliedEnabled = enabled;
            world = currentWorld;
            lastTeleport = player.lastServerTeleport;
        }
        return true;
    }

    public record Click(int slot, int button, boolean quickMove) {}

    public enum Outcome { TRANSFERRED, EMPTY, OTHER }

    private record PendingClick(Click click, long nanos) {}

    private static final class Window {
        private final long sequence;
        private final long startedAt;
        private final ArrayDeque<PendingClick> pending = new ArrayDeque<>();
        private final BitSet slots = new BitSet(MAX_SLOTS);
        private long lastTransfer;
        private long closedAt;
        private boolean closed;
        private boolean invalid;
        private int clicks;
        private int misses;
        private double sumMillis;
        private double sumSquaredMillis;

        private Window(long sequence, long startedAt) {
            this.sequence = sequence;
            this.startedAt = startedAt;
        }

        private String evaluate(long now) {
            int distinctSlots = slots.cardinality();
            if (invalid || !closed || !pending.isEmpty() || now - closedAt < 0
                    || now - closedAt > MAX_EVENT_DELAY || distinctSlots < MIN_DISTINCT_SLOTS || misses > 1) return null;
            double closeMillis = (closedAt - lastTransfer) / NANOS_PER_MILLI;
            double mean = sumMillis / (distinctSlots - 1);
            double deviation = Math.sqrt(Math.max(0, sumSquaredMillis / (distinctSlots - 1) - mean * mean));
            if (closeMillis < MIN_PACKET_GAP_MILLIS || closeMillis > 125 || mean > 105 || deviation > mean * 0.14) {
                return null;
            }
            return String.format(Locale.ROOT, "slots=%d, mean=%.1fms, deviation=%.1fms, close=%.1fms",
                    distinctSlots, mean, deviation, closeMillis);
        }
    }
}
