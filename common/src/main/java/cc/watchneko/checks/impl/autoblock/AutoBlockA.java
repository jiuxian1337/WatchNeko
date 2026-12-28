package cc.watchneko.checks.impl.autoblock;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;

import java.util.ArrayDeque;
import java.util.Locale;

@CheckData(
        name = "AutoBlockA",
        description = "Packet choke-and-flush bursts phase-locked to block-attack transitions",
        setback = -1
)
public final class AutoBlockA extends Check implements PacketCheck {
    private final BlinkTracker tracker = new BlinkTracker();
    private long lastTeleport;
    private int currentSlot = -1;
    private boolean blocking;
    private boolean blockingOffhand;
    private int blockingSlot = -1;

    public AutoBlockA(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || player.inVehicle()
                || player.packetStateData.lastPacketWasTeleport
                || lastTeleport != player.lastServerTeleport) {
            lastTeleport = player.lastServerTeleport;
            blocking = false;
            tracker.resetBurst();
            return;
        }
        if (event.isCancelled()) return;
        if (currentSlot < 0) currentSlot = player.packetStateData.lastSlotSelected;

        long now = System.nanoTime();
        var type = event.getPacketType();

        if (isTransaction(type)) {
            tracker.onTransaction(now);
            return;
        }

        if (isTickPacket(type)) {
            if (!player.packetStateData.isSlowedByUsingItem()) blocking = false;
            String verbose = tracker.onTick(now);
            if (verbose != null) flagAndAlert(verbose);
            return;
        }

        if (CombatPackets.attackTarget(event) >= 0) {
            tracker.onAttack();
            return;
        }

        InteractionHand useHand = BlockItems.useItemHand(event);
        if (useHand != null) {
            if (player.packetStateData.isSlowedByUsingItem()
                    && (BlockItems.isSwordBlock(player, useHand) || BlockItems.isShieldBlock(player, useHand))) {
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

        if (type == PacketType.Play.Client.PLAYER_DIGGING && blocking) {
            DiggingAction action = new WrapperPlayClientPlayerDigging(event).getAction();
            if (action == DiggingAction.RELEASE_USE_ITEM || action == DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                blocking = false;
                tracker.onBlockRelease();
            }
        }
    }

    static final class BlinkTracker {
        private static final double STALL_MIN_MS = 80.0;
        private static final double STALL_MAX_MS = 350.0;
        private static final double FLUSH_MAX_MS = 12.0;
        private static final double MAX_AVG_FLUSH_MS = 8.0;
        private static final double MAX_GAP_MS = 1000.0;
        private static final int WINDOW = 12;
        private static final int MIN_TRANSITIONS = 10;
        private static final double MIN_BURST_RATE = 0.65;
        private static final double MAX_BASELINE_RATE = 0.15;
        private static final long COMBAT_WINDOW_NANOS = 12_000_000_000L;
        private static final int RING_CAPACITY = 8;
        private static final int DEFER_TICKS = 2;
        private static final int BASELINE_CHUNK_TICKS = 3;
        private static final int BASELINE_WINDOW = 60;
        private static final int MIN_BASELINE_CHUNKS = 8;

        private final TickSlot[] ring = new TickSlot[RING_CAPACITY];
        private final ArrayDeque<Sample> transitions = new ArrayDeque<>();
        private final boolean[] baseline = new boolean[BASELINE_WINDOW];

        private int ringCount;
        private long tickCounter;
        private long lastTickNanos;
        private long lastTxNanos;

        private boolean pendingAttack;
        private boolean pendingBlockStart;
        private boolean pendingBlockRelease;

        private int nextBurstId;
        private int currentBurstId;
        private int burstFlushes;
        private boolean prevWasStall;
        private long stallStartNanos;
        private long stallEndNanos;

        private int chunkTicks;
        private boolean chunkBurst;
        private int baselineCursor;
        private int baselineCount;
        private int baselineBursts;

        BlinkTracker() {
            for (int i = 0; i < RING_CAPACITY; i++) ring[i] = new TickSlot();
        }

        void onAttack() { pendingAttack = true; }
        void onBlockStart() { pendingBlockStart = true; }
        void onBlockRelease() { pendingBlockRelease = true; }
        void onTransaction(long now) { lastTxNanos = now; }

        void resetBurst() {
            pendingAttack = pendingBlockStart = pendingBlockRelease = false;
            prevWasStall = false;
            currentBurstId = burstFlushes = ringCount = chunkTicks = 0;
            chunkBurst = false;
            lastTickNanos = 0;
        }

        String onTick(long now) {
            boolean attack = pendingAttack;
            boolean blockStart = pendingBlockStart;
            boolean blockRelease = pendingBlockRelease;
            pendingAttack = pendingBlockStart = pendingBlockRelease = false;

            if (lastTickNanos == 0) {
                lastTickNanos = now;
                return null;
            }

            long prev = lastTickNanos;
            double deltaMs = (now - prev) / 1_000_000.0;
            lastTickNanos = now;
            if (deltaMs < 0.0 || deltaMs > MAX_GAP_MS) {
                prevWasStall = false;
                currentBurstId = burstFlushes = ringCount = chunkTicks = 0;
                chunkBurst = false;
                return null;
            }

            boolean isStall = deltaMs >= STALL_MIN_MS && deltaMs <= STALL_MAX_MS;
            boolean isFlush = deltaMs <= FLUSH_MAX_MS;

            int burstId = 0;
            boolean selectiveTx = false;
            if (isFlush && prevWasStall && ringCount > 0) {
                currentBurstId = ++nextBurstId;
                burstFlushes = 1;
                burstId = currentBurstId;
                selectiveTx = lastTxNanos > stallStartNanos && lastTxNanos < stallEndNanos;
                TickSlot stall = slotAt(0);
                stall.burstId = currentBurstId;
                stall.selectiveTx = selectiveTx;
            } else if (isFlush && currentBurstId != 0 && burstFlushes < 6) {
                burstFlushes++;
                burstId = currentBurstId;
                selectiveTx = slotAt(0).selectiveTx;
            } else {
                currentBurstId = burstFlushes = 0;
            }

            prevWasStall = isStall;
            if (isStall) {
                stallStartNanos = prev;
                stallEndNanos = now;
            }

            TickSlot slot = pushSlot();
            slot.nanos = now;
            slot.deltaMs = deltaMs;
            slot.attack = attack;
            slot.blockEvent = blockStart || blockRelease;
            slot.isFlush = isFlush && burstId != 0;
            slot.burstId = burstId;
            slot.selectiveTx = selectiveTx;

            return ringCount > DEFER_TICKS ? evaluateCenter() : null;
        }

        private String evaluateCenter() {
            TickSlot center = slotAt(DEFER_TICKS);
            int maxPast = Math.min(2, ringCount - 1 - DEFER_TICKS);

            boolean nearAttack = false;
            boolean nearBlock = false;
            for (int d = -DEFER_TICKS; d <= maxPast; d++) {
                TickSlot s = slotAt(DEFER_TICKS + d);
                if (s.attack) nearAttack = true;
                if (s.blockEvent) nearBlock = true;
            }

            if (center.attack && nearBlock) {
                chunkTicks = 0;
                chunkBurst = false;
                return recordTransition(center, Math.min(1, maxPast));
            }

            if (!nearAttack && !nearBlock) {
                if (center.burstId != 0) chunkBurst = true;
                if (++chunkTicks >= BASELINE_CHUNK_TICKS) {
                    recordBaseline(chunkBurst);
                    chunkTicks = 0;
                    chunkBurst = false;
                }
            }
            return null;
        }

        private String recordTransition(TickSlot center, int pastSpan) {
            int alignedId = 0;
            for (int d = -1; d <= pastSpan; d++) {
                int id = slotAt(DEFER_TICKS + d).burstId;
                if (id != 0 && burstBridges(id)) {
                    alignedId = id;
                    break;
                }
            }

            double flushMs = 0.0;
            boolean selectiveTx = false;
            if (alignedId != 0) {
                double sum = 0.0;
                int count = 0;
                for (int i = 0; i < ringCount; i++) {
                    TickSlot s = slotAt(i);
                    if (s.burstId == alignedId) {
                        if (s.isFlush) {
                            sum += s.deltaMs;
                            count++;
                        }
                        if (s.selectiveTx) selectiveTx = true;
                    }
                }
                flushMs = count > 0 ? sum / count : FLUSH_MAX_MS;
            }

            long cutoff = center.nanos - COMBAT_WINDOW_NANOS;
            while (!transitions.isEmpty() && transitions.peekFirst().nanos() < cutoff) transitions.pollFirst();
            transitions.addLast(new Sample(center.nanos, alignedId != 0, flushMs, selectiveTx));
            if (transitions.size() > WINDOW) transitions.pollFirst();
            if (transitions.size() < MIN_TRANSITIONS) return null;

            int total = transitions.size();
            int bursts = 0;
            int selTx = 0;
            double flushSum = 0.0;
            for (Sample s : transitions) {
                if (s.burst()) {
                    bursts++;
                    flushSum += s.flushMs();
                    if (s.selectiveTx()) selTx++;
                }
            }
            if (bursts == 0) return null;

            double transRate = (double) bursts / total;
            double avgFlush = flushSum / bursts;
            double bgRate = baselineCount > 0 ? (double) baselineBursts / baselineCount : 0.0;
            double reqRate = baselineCount < MIN_BASELINE_CHUNKS ? 0.75 : MIN_BURST_RATE;

            if (transRate < reqRate || avgFlush > MAX_AVG_FLUSH_MS
                    || bgRate > MAX_BASELINE_RATE || transRate < bgRate * 3.5 + 0.35) {
                return null;
            }

            transitions.clear();
            return String.format(Locale.ROOT, "bursts=%d/%d (%.0f%%), bg=%.0f%%, flush=%.2fms, selTx=%d",
                    bursts, total, transRate * 100.0, bgRate * 100.0, avgFlush, selTx);
        }

        private boolean burstBridges(int burstId) {
            boolean hasAttack = false;
            boolean hasBlock = false;
            for (int i = 0; i < ringCount; i++) {
                TickSlot s = slotAt(i);
                if (s.burstId == burstId) {
                    if (s.attack) hasAttack = true;
                    if (s.blockEvent) hasBlock = true;
                }
            }
            return hasAttack && hasBlock;
        }

        private void recordBaseline(boolean burst) {
            if (baselineCount == BASELINE_WINDOW) {
                if (baseline[baselineCursor]) baselineBursts--;
            } else {
                baselineCount++;
            }
            baseline[baselineCursor] = burst;
            if (burst) baselineBursts++;
            baselineCursor = (baselineCursor + 1) % BASELINE_WINDOW;
        }

        private TickSlot pushSlot() {
            tickCounter++;
            if (ringCount < RING_CAPACITY) ringCount++;
            return ring[(int) (tickCounter % RING_CAPACITY)];
        }

        private TickSlot slotAt(int offset) {
            int idx = (int) ((tickCounter - offset) % RING_CAPACITY);
            return ring[idx < 0 ? idx + RING_CAPACITY : idx];
        }

        private record Sample(long nanos, boolean burst, double flushMs, boolean selectiveTx) {}

        private static final class TickSlot {
            long nanos;
            double deltaMs;
            boolean attack;
            boolean blockEvent;
            boolean isFlush;
            int burstId;
            boolean selectiveTx;
        }
    }
}
