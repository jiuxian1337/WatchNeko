package cc.watchneko.checks.impl.autoblock;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerHeldItemChange;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

@CheckData(
        name = "AutoBlockA",
        description = "Packet choke-and-flush bursts phase-locked to block-attack transitions",
        setback = -1
)
public final class AutoBlockA extends Check implements PacketCheck {
    private volatile Settings settings = Settings.DEFAULTS;
    private Settings appliedSettings;
    private BlinkTracker tracker = new BlinkTracker(Settings.DEFAULTS);
    private long lastTeleport;
    private int currentSlot = -1;
    private boolean blocking;
    private boolean blockingOffhand;
    private int blockingSlot = -1;

    public AutoBlockA(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        double stallMinMs = clamp(config.getDoubleElse("AutoBlockA.stall-min-ms", 80.0), 60.0, 250.0);
        double stallMaxMs = clamp(config.getDoubleElse("AutoBlockA.stall-max-ms", 350.0), stallMinMs + 40.0, 750.0);
        double flushMaxMs = clamp(config.getDoubleElse("AutoBlockA.flush-max-ms", 12.0), 2.0, 25.0);
        double maxAvgFlushMs = clamp(config.getDoubleElse("AutoBlockA.max-avg-flush-ms", 8.0), 1.0, flushMaxMs);
        int windowSize = clampInt(config.getIntElse("AutoBlockA.window-size", 12), 6, 32);
        int minTransitions = clampInt(config.getIntElse("AutoBlockA.min-transitions", 10), 6, windowSize);
        double minBurstRate = clamp(config.getDoubleElse("AutoBlockA.min-burst-rate", 0.65), 0.5, 1.0);
        double maxBaselineRate = clamp(config.getDoubleElse("AutoBlockA.max-baseline-rate", 0.15), 0.02, 0.4);
        long combatWindowMs = clampLong(config.getLongElse("AutoBlockA.combat-window-ms", 12_000L), 3_000L, 30_000L);
        settings = new Settings(
                config.getBooleanElse("AutoBlockA.enabled", true),
                stallMinMs,
                stallMaxMs,
                flushMaxMs,
                maxAvgFlushMs,
                windowSize,
                minTransitions,
                minBurstRate,
                maxBaselineRate,
                combatWindowMs
        );
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        var type = event.getPacketType();
        if (type == PacketType.Play.Server.HELD_ITEM_CHANGE) {
            int slot = new WrapperPlayServerHeldItemChange(event).getSlot();
            if (slot >= 0 && slot <= 8) {
                currentSlot = slot;
                if (!blockingOffhand) blocking = false;
            }
        } else if (type == PacketType.Play.Server.RESPAWN || type == PacketType.Play.Server.OPEN_WINDOW) {
            blocking = false;
            tracker.resetBurst();
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        Settings current = settings;
        if (current != appliedSettings) {
            appliedSettings = current;
            tracker = new BlinkTracker(current);
            blocking = false;
        }
        if (!current.enabled() || !isDetectionEnabled()
                || player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR
                || player.inVehicle()
                || player.packetStateData.lastPacketWasTeleport
                || lastTeleport != player.lastServerTeleport
                || player.getSetbackTeleportUtil().shouldBlockMovement()) {
            lastTeleport = player.lastServerTeleport;
            blocking = false;
            tracker.resetBurst();
            return;
        }
        if (event.isCancelled()) return;

        if (currentSlot < 0) {
            currentSlot = player.packetStateData.lastSlotSelected;
        }

        long now = System.nanoTime();
        var type = event.getPacketType();

        if (isTransaction(type)) {
            tracker.onTransaction(now);
            return;
        }

        if (isTickPacket(type)) {
            if (!player.packetStateData.isSlowedByUsingItem()) {
                blocking = false;
            }
            Match match = tracker.onTick(now, blocking);
            if (match != null) {
                flagAndAlert(String.format(
                        Locale.ROOT,
                        "bursts=%d/%d (%.0f%%), bg=%.0f%%, flush=%.2fms, selTx=%d",
                        match.transitionBursts(),
                        match.transitionTotal(),
                        match.transitionRate() * 100.0,
                        match.baselineRate() * 100.0,
                        match.avgFlushMs(),
                        match.selectiveTxBursts()
                ));
            }
            return;
        }

        if (CombatPackets.attackTarget(event) >= 0) {
            tracker.onAttack();
            return;
        }

        InteractionHand useHand = BlockItems.useItemHand(event);
        if (useHand != null) {
            if (player.packetStateData.isSlowedByUsingItem() && BlockItems.isBlockingItem(player, useHand)) {
                blocking = true;
                blockingOffhand = useHand == InteractionHand.OFF_HAND;
                blockingSlot = currentSlot;
                tracker.onBlockStart();
            }
            return;
        }

        if (type == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            int slot = new WrapperPlayClientHeldItemChange(event).getSlot();
            if (slot >= 0 && slot <= 8 && slot != currentSlot) {
                int prev = currentSlot;
                currentSlot = slot;
                if (blocking && !blockingOffhand && prev == blockingSlot) {
                    blocking = false;
                    tracker.onBlockRelease();
                }
            }
            return;
        }

        if (type == PacketType.Play.Client.PLAYER_DIGGING) {
            DiggingAction action = new WrapperPlayClientPlayerDigging(event).getAction();
            if (action == DiggingAction.RELEASE_USE_ITEM) {
                if (blocking) {
                    blocking = false;
                    tracker.onBlockRelease();
                }
            } else if (action == DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                if (blocking) {
                    blocking = false;
                    tracker.onBlockRelease();
                }
            }
        }
    }

    private static double clamp(double value, double min, double max) {
        if (!Double.isFinite(value)) return min;
        return Math.max(min, Math.min(max, value));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    record Settings(
            boolean enabled,
            double stallMinMs,
            double stallMaxMs,
            double flushMaxMs,
            double maxAvgFlushMs,
            int windowSize,
            int minTransitions,
            double minBurstRate,
            double maxBaselineRate,
            long combatWindowMs
    ) {
        static final Settings DEFAULTS = new Settings(
                true, 80.0, 350.0, 12.0, 8.0, 12, 10, 0.65, 0.15, 12_000L
        );
    }

    record Match(
            int transitionBursts,
            int transitionTotal,
            double transitionRate,
            double baselineRate,
            double avgFlushMs,
            int selectiveTxBursts
    ) {
    }

    /**
     * Evaluates wall-clock tick stall-then-flush bursts against block-attack transitions
     * versus non-transition movement/idle baseline chunks.
     */
    static final class BlinkTracker {
        private static final double MAX_CONTINUOUS_GAP_MS = 1000.0;
        private static final int MAX_BURST_FLUSHES = 6;
        private static final int RING_CAPACITY = 8;
        private static final int DEFER_TICKS = 2;
        private static final int BASELINE_CHUNK_TICKS = 3;
        private static final int BASELINE_WINDOW_CHUNKS = 60;
        private static final int MIN_BASELINE_CHUNKS = 8;

        private final Settings settings;
        private final TickSlot[] ring = new TickSlot[RING_CAPACITY];
        private final ArrayDeque<TransitionSample> transitions = new ArrayDeque<>();
        private final boolean[] baselineChunks = new boolean[BASELINE_WINDOW_CHUNKS];

        private int ringCount;
        private long tickCounter;
        private long lastTickNanos;
        private long lastTransactionNanos;

        // Pending flags accumulated between consecutive tick packets.
        private boolean pendingAttack;
        private boolean pendingBlockStart;
        private boolean pendingBlockRelease;

        // Active stall/flush state.
        private int activeBurstId;
        private int currentBurstId;
        private int burstFlushCount;
        private boolean prevWasStall;
        private long prevStallStartNanos;
        private long prevStallEndNanos;
        private int prevStallBurstId;

        // Baseline chunk accumulator (only non-transition ticks).
        private int chunkTickCount;
        private boolean chunkHadBurst;
        private int baselineCursor;
        private int baselineCount;
        private int baselineBurstCount;

        BlinkTracker(Settings settings) {
            this.settings = settings;
            for (int i = 0; i < RING_CAPACITY; i++) {
                ring[i] = new TickSlot();
            }
        }

        void onAttack() {
            pendingAttack = true;
        }

        void onBlockStart() {
            pendingBlockStart = true;
        }

        void onBlockRelease() {
            pendingBlockRelease = true;
        }

        void onTransaction(long nowNanos) {
            lastTransactionNanos = nowNanos;
        }

        void resetBurst() {
            pendingAttack = false;
            pendingBlockStart = false;
            pendingBlockRelease = false;
            prevWasStall = false;
            currentBurstId = 0;
            burstFlushCount = 0;
            ringCount = 0;
            lastTickNanos = 0;
            chunkTickCount = 0;
            chunkHadBurst = false;
        }

        Match onTick(long nowNanos, boolean blockingNow) {
            boolean hadAttack = pendingAttack;
            boolean hadBlockStart = pendingBlockStart;
            boolean hadBlockRelease = pendingBlockRelease;
            pendingAttack = false;
            pendingBlockStart = false;
            pendingBlockRelease = false;

            if (lastTickNanos == 0) {
                lastTickNanos = nowNanos;
                return null;
            }

            long prevNanos = lastTickNanos;
            double deltaMs = (nowNanos - prevNanos) / 1_000_000.0;
            lastTickNanos = nowNanos;

            if (deltaMs < 0.0 || deltaMs > MAX_CONTINUOUS_GAP_MS) {
                prevWasStall = false;
                currentBurstId = 0;
                burstFlushCount = 0;
                ringCount = 0;
                chunkTickCount = 0;
                chunkHadBurst = false;
                return null;
            }

            boolean isStall = deltaMs >= settings.stallMinMs() && deltaMs <= settings.stallMaxMs();
            boolean isFlush = deltaMs <= settings.flushMaxMs();

            int burstId = 0;
            boolean selectiveTx = false;
            if (isFlush && prevWasStall && ringCount > 0) {
                activeBurstId++;
                currentBurstId = activeBurstId;
                burstFlushCount = 1;
                burstId = currentBurstId;
                selectiveTx = lastTransactionNanos > prevStallStartNanos && lastTransactionNanos < prevStallEndNanos;
                TickSlot stallSlot = slotAtOffset(0);
                stallSlot.burstId = currentBurstId;
                stallSlot.selectiveTx = selectiveTx;
                prevStallBurstId = currentBurstId;
            } else if (isFlush && currentBurstId != 0 && burstFlushCount < MAX_BURST_FLUSHES) {
                burstFlushCount++;
                burstId = currentBurstId;
                selectiveTx = prevStallBurstId == currentBurstId && ringCount > 0 && slotAtOffset(0).selectiveTx;
            } else {
                currentBurstId = 0;
                burstFlushCount = 0;
            }

            prevWasStall = isStall;
            if (isStall) {
                prevStallStartNanos = prevNanos;
                prevStallEndNanos = nowNanos;
                prevStallBurstId = 0;
            }

            TickSlot slot = pushSlot();
            slot.tick = tickCounter;
            slot.nanos = nowNanos;
            slot.deltaMs = deltaMs;
            slot.hadAttack = hadAttack;
            slot.hadBlockStart = hadBlockStart;
            slot.hadBlockRelease = hadBlockRelease;
            slot.blocking = blockingNow;
            slot.isFlush = isFlush && burstId != 0;
            slot.burstId = burstId;
            slot.selectiveTx = selectiveTx;

            if (ringCount <= DEFER_TICKS) {
                return null;
            }

            // Evaluate the tick at offset DEFER_TICKS (2 ticks ago), now that [T-2 .. T+2] are all observed.
            return evaluateCenter(DEFER_TICKS);
        }

        private Match evaluateCenter(int centerOffset) {
            TickSlot center = slotAtOffset(centerOffset);
            int maxPast = Math.min(2, ringCount - 1 - centerOffset);
            int maxFuture = Math.min(2, centerOffset);

            boolean nearbyAttack = false;
            boolean nearbyBlockEvent = false;
            for (int d = -maxFuture; d <= maxPast; d++) {
                TickSlot s = slotAtOffset(centerOffset + d);
                if (s.hadAttack) nearbyAttack = true;
                if (s.hadBlockStart || s.hadBlockRelease) nearbyBlockEvent = true;
            }

            if (center.hadAttack && nearbyBlockEvent) {
                // This attack is part of an active block-attack transition.
                chunkTickCount = 0;
                chunkHadBurst = false;
                return recordTransition(center, centerOffset, maxPast, maxFuture);
            }

            if (!nearbyAttack && !nearbyBlockEvent) {
                chunkTickCount++;
                if (center.burstId != 0) {
                    chunkHadBurst = true;
                }
                if (chunkTickCount >= BASELINE_CHUNK_TICKS) {
                    recordBaselineChunk(chunkHadBurst);
                    chunkTickCount = 0;
                    chunkHadBurst = false;
                }
            }
            return null;
        }

        private Match recordTransition(TickSlot center, int centerOffset, int maxPast, int maxFuture) {
            // Check whether a single contiguous stall->flush burst bridges BOTH attack and block/release.
            int alignedBurstId = 0;
            for (int d = -Math.min(1, maxFuture); d <= Math.min(1, maxPast); d++) {
                int candidateId = slotAtOffset(centerOffset + d).burstId;
                if (candidateId != 0 && burstBridgesBlockAndAttack(candidateId)) {
                    alignedBurstId = candidateId;
                    break;
                }
            }

            boolean burstAligned = alignedBurstId != 0;
            double flushMs = 0.0;
            boolean selectiveTx = false;
            if (burstAligned) {
                double sum = 0.0;
                int count = 0;
                for (int i = 0; i < ringCount; i++) {
                    TickSlot s = slotAtOffset(i);
                    if (s.burstId == alignedBurstId) {
                        if (s.isFlush) {
                            sum += s.deltaMs;
                            count++;
                        }
                        if (s.selectiveTx) {
                            selectiveTx = true;
                        }
                    }
                }
                flushMs = count > 0 ? sum / count : settings.flushMaxMs();
            }

            long cutoffNanos = center.nanos - TimeUnit.MILLISECONDS.toNanos(settings.combatWindowMs());
            while (!transitions.isEmpty() && transitions.peekFirst().nanos() < cutoffNanos) {
                transitions.pollFirst();
            }
            transitions.addLast(new TransitionSample(center.nanos, burstAligned, flushMs, selectiveTx));
            while (transitions.size() > settings.windowSize()) {
                transitions.pollFirst();
            }

            if (transitions.size() < settings.minTransitions()) {
                return null;
            }

            int total = transitions.size();
            int bursts = 0;
            int selectiveCount = 0;
            double flushSum = 0.0;
            for (TransitionSample sample : transitions) {
                if (sample.burstAligned()) {
                    bursts++;
                    flushSum += sample.flushMs();
                    if (sample.selectiveTx()) {
                        selectiveCount++;
                    }
                }
            }

            if (bursts == 0) return null;

            double transRate = (double) bursts / total;
            double avgFlushMs = flushSum / bursts;
            double bgRate = baselineCount > 0 ? (double) baselineBurstCount / baselineCount : 0.0;

            double requiredRate = baselineCount < MIN_BASELINE_CHUNKS
                    ? Math.max(settings.minBurstRate(), 0.75)
                    : settings.minBurstRate();

            if (transRate < requiredRate) return null;
            if (avgFlushMs > settings.maxAvgFlushMs()) return null;
            if (bgRate > settings.maxBaselineRate()) return null;
            if (transRate < bgRate * 3.5 + 0.35) return null;

            transitions.clear();
            return new Match(bursts, total, transRate, bgRate, avgFlushMs, selectiveCount);
        }

        private boolean burstBridgesBlockAndAttack(int burstId) {
            boolean hasAttack = false;
            boolean hasBlock = false;
            for (int i = 0; i < ringCount; i++) {
                TickSlot s = slotAtOffset(i);
                if (s.burstId == burstId) {
                    if (s.hadAttack) hasAttack = true;
                    if (s.hadBlockStart || s.hadBlockRelease) hasBlock = true;
                }
            }
            return hasAttack && hasBlock;
        }

        private void recordBaselineChunk(boolean hadBurst) {
            if (baselineCount == BASELINE_WINDOW_CHUNKS) {
                if (baselineChunks[baselineCursor]) {
                    baselineBurstCount--;
                }
            } else {
                baselineCount++;
            }
            baselineChunks[baselineCursor] = hadBurst;
            if (hadBurst) {
                baselineBurstCount++;
            }
            baselineCursor = (baselineCursor + 1) % BASELINE_WINDOW_CHUNKS;
        }

        private TickSlot pushSlot() {
            tickCounter++;
            int idx = (int) (tickCounter % RING_CAPACITY);
            if (ringCount < RING_CAPACITY) {
                ringCount++;
            }
            return ring[idx];
        }

        /** offset=0 is the newest tick, offset=1 is 1 tick ago, etc. */
        private TickSlot slotAtOffset(int offset) {
            int idx = (int) ((tickCounter - offset) % RING_CAPACITY);
            if (idx < 0) idx += RING_CAPACITY;
            return ring[idx];
        }

        private record TransitionSample(long nanos, boolean burstAligned, double flushMs, boolean selectiveTx) {
        }

        private static final class TickSlot {
            long tick;
            long nanos;
            double deltaMs;
            boolean hadAttack;
            boolean hadBlockStart;
            boolean hadBlockRelease;
            boolean blocking;
            boolean isFlush;
            int burstId;
            boolean selectiveTx;
        }
    }
}
