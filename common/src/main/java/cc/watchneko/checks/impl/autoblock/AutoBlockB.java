package cc.watchneko.checks.impl.autoblock;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerHeldItemChange;

import java.util.ArrayDeque;
import java.util.Locale;

@CheckData(
        name = "AutoBlockB",
        description = "Repeated idle hotbar or offhand bounces cancelling block before attacks",
        setback = -1
)
public final class AutoBlockB extends Check implements PacketCheck {
    private final BounceTracker tracker = new BounceTracker();
    private long lastTeleport;

    public AutoBlockB(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.HELD_ITEM_CHANGE) {
            int slot = new WrapperPlayServerHeldItemChange(event).getSlot();
            if (slot >= 0 && slot <= 8) tracker.onServerSlotChange(slot);
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || player.inVehicle()
                || player.packetStateData.lastPacketWasTeleport
                || lastTeleport != player.lastServerTeleport) {
            lastTeleport = player.lastServerTeleport;
            tracker.resetPending();
            return;
        }
        if (event.isCancelled()) return;
        tracker.initSlot(player.packetStateData.lastSlotSelected);

        var type = event.getPacketType();

        if (isTickPacket(type)) {
            tracker.onTick(player.packetStateData.isSlowedByUsingItem());
            return;
        }

        if (type == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            tracker.onHeldItemChange(new WrapperPlayClientHeldItemChange(event).getSlot());
            return;
        }

        if (CombatPackets.attackTarget(event) >= 0) {
            String verbose = tracker.onAttack(System.nanoTime());
            if (verbose != null) flagAndAlert(verbose);
            return;
        }

        InteractionHand useHand = BlockItems.useItemHand(event);
        if (useHand != null) {
            boolean sword = BlockItems.isSwordBlock(player, useHand);
            boolean shield = BlockItems.isShieldBlock(player, useHand);
            if (player.packetStateData.isSlowedByUsingItem() && (sword || shield)) {
                tracker.onBlockStart(useHand == InteractionHand.OFF_HAND, shield);
            } else {
                tracker.onTempActivity();
            }
            return;
        }

        if (type == PacketType.Play.Client.PLAYER_DIGGING) {
            DiggingAction action = new WrapperPlayClientPlayerDigging(event).getAction();
            if (action == DiggingAction.RELEASE_USE_ITEM) {
                tracker.onBlockRelease();
            } else if (action == DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                tracker.onSwapOffhand();
            } else {
                tracker.onTempActivity();
            }
            return;
        }

        if (type == PacketType.Play.Client.INTERACT_ENTITY
                || type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || type == PacketType.Play.Client.ANIMATION
                || type == PacketType.Play.Client.CLICK_WINDOW) {
            tracker.onTempActivity();
        }
    }

    static final class BounceTracker {
        private static final int REQUIRED_BOUNCES = 4;
        private static final int MAX_TEMP_TICKS = 2;
        private static final int MAX_RETURN_ATTACK_TICKS = 2;
        private static final long WINDOW_NANOS = 12_000_000_000L;
        private static final int CLEAN_DECAY_STEP = 4;

        private enum State { IDLE, ON_TEMP, AWAITING_ATTACK }

        private final ArrayDeque<Sample> bounces = new ArrayDeque<>();
        private int currentSlot = -1;
        private boolean blocking;
        private boolean blockingOffhand;
        private boolean blockingShield;
        private int blockingSlot = -1;

        private State state = State.IDLE;
        private boolean offhandBounce;
        private int originSlot = -1;
        private int tempSlot = -1;
        private int ticksOnTemp;
        private int ticksSinceReturn;

        private long tick;
        private long lastNormalReleaseTick = Long.MIN_VALUE;
        private int cleanAttacks;

        void initSlot(int slot) {
            if (currentSlot < 0 && slot >= 0 && slot <= 8) currentSlot = slot;
        }

        void onServerSlotChange(int slot) {
            currentSlot = slot;
            if (!blockingOffhand) blocking = false;
            abort();
        }

        void resetPending() {
            blocking = false;
            abort();
        }

        void onBlockStart(boolean offhand, boolean shield) {
            if (state != State.IDLE) abort();
            blocking = true;
            blockingOffhand = offhand;
            blockingShield = shield;
            blockingSlot = currentSlot;
        }

        void onBlockRelease() {
            if (blocking) {
                blocking = false;
                lastNormalReleaseTick = tick;
            }
            if (state == State.ON_TEMP) abort();
        }

        void onHeldItemChange(int slot) {
            if (slot < 0 || slot > 8 || slot == currentSlot) return;
            int prev = currentSlot;
            currentSlot = slot;

            if (state == State.IDLE) {
                if (blocking && !blockingOffhand && prev == blockingSlot) {
                    blocking = false;
                    state = State.ON_TEMP;
                    offhandBounce = false;
                    originSlot = prev;
                    tempSlot = slot;
                    ticksOnTemp = 0;
                }
            } else if (state == State.ON_TEMP && !offhandBounce && slot == originSlot && ticksOnTemp <= MAX_TEMP_TICKS) {
                state = State.AWAITING_ATTACK;
                ticksSinceReturn = 0;
            } else {
                abort();
            }
        }

        void onSwapOffhand() {
            if (state == State.IDLE) {
                if (blocking && blockingShield) {
                    blocking = false;
                    state = State.ON_TEMP;
                    offhandBounce = true;
                    originSlot = currentSlot;
                    tempSlot = -1;
                    ticksOnTemp = 0;
                }
            } else if (state == State.ON_TEMP && offhandBounce && ticksOnTemp <= MAX_TEMP_TICKS) {
                state = State.AWAITING_ATTACK;
                ticksSinceReturn = 0;
            } else {
                abort();
            }
        }

        void onTempActivity() {
            if (state == State.ON_TEMP) abort();
        }

        String onAttack(long now) {
            if (state == State.ON_TEMP) {
                abort();
                return null;
            }
            if (state == State.AWAITING_ATTACK && ticksSinceReturn <= MAX_RETURN_ATTACK_TICKS) {
                boolean offhand = offhandBounce;
                int usedTemp = tempSlot;
                int tempTicks = ticksOnTemp;
                abort();

                long cutoff = now - WINDOW_NANOS;
                while (!bounces.isEmpty() && bounces.peekFirst().nanos() < cutoff) bounces.pollFirst();
                bounces.addLast(new Sample(now, offhand, usedTemp, tempTicks));
                cleanAttacks = 0;
                if (bounces.size() < REQUIRED_BOUNCES) return null;

                int total = bounces.size();
                int tickSum = 0;
                int sameTemp = 0;
                for (Sample s : bounces) {
                    tickSum += s.tempTicks();
                    if (s.offhand() == offhand && s.tempSlot() == usedTemp) sameTemp++;
                }
                bounces.clear();
                return String.format(Locale.ROOT, "kind=%s, bounces=%d, tempSlot=%d, avgTempTicks=%.1f, sameTemp=%d",
                        offhand ? "offhand" : "slot", total, usedTemp, (double) tickSum / total, sameTemp);
            }

            if (tick - lastNormalReleaseTick <= 3 && !bounces.isEmpty() && ++cleanAttacks >= CLEAN_DECAY_STEP) {
                cleanAttacks = 0;
                bounces.pollFirst();
            }
            return null;
        }

        void onTick(boolean stillUsing) {
            tick++;
            if (!stillUsing) blocking = false;
            if (state == State.ON_TEMP && ++ticksOnTemp > MAX_TEMP_TICKS) {
                abort();
            } else if (state == State.AWAITING_ATTACK && ++ticksSinceReturn > MAX_RETURN_ATTACK_TICKS) {
                abort();
            }
        }

        private void abort() {
            state = State.IDLE;
            originSlot = tempSlot = -1;
            ticksOnTemp = ticksSinceReturn = 0;
        }

        private record Sample(long nanos, boolean offhand, int tempSlot, int tempTicks) {}
    }
}
