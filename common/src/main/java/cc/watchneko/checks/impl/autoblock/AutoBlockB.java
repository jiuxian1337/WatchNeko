package cc.watchneko.checks.impl.autoblock;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.latency.CompensatedCooldown;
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
    private static final int REQUIRED_BOUNCES = 4;
    private static final int MAX_TEMP_TICKS = 2;
    private static final int MAX_RETURN_ATTACK_TICKS = 2;
    private static final long WINDOW_NANOS = 12_000_000_000L;
    private static final int CLEAN_DECAY_STEP = 4;

    private enum State { IDLE, ON_TEMP, AWAITING_ATTACK }

    private final ArrayDeque<Sample> bounces = new ArrayDeque<>();
    private long lastTeleport;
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

    public AutoBlockB(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.HELD_ITEM_CHANGE) {
            int slot = new WrapperPlayServerHeldItemChange(event).getSlot();
            if (slot >= 0 && slot <= 8) {
                player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), () -> {
                    currentSlot = slot;
                    if (!blockingOffhand) blocking = false;
                    abort();
                });
            }
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || player.inVehicle()
                || player.packetStateData.lastPacketWasTeleport
                || lastTeleport != player.lastServerTeleport) {
            lastTeleport = player.lastServerTeleport;
            blocking = false;
            abort();
            return;
        }
        if (event.isCancelled()) return;
        if (currentSlot < 0) {
            int selected = player.packetStateData.lastSlotSelected;
            if (selected >= 0 && selected <= 8) currentSlot = selected;
        }

        var type = event.getPacketType();

        if (isTickPacket(type)) {
            tick++;
            var cooldown = player.checkManager.getPositionCheck(CompensatedCooldown.class);
            if (!player.packetStateData.isSlowedByUsingItem()
                    || (blockingShield && cooldown != null && cooldown.hasItem(player.inventory.getItemInHand(blockingOffhand ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND)))) {
                blocking = false;
            }
            if (state == State.ON_TEMP && ++ticksOnTemp > MAX_TEMP_TICKS) {
                abort();
            } else if (state == State.AWAITING_ATTACK && ++ticksSinceReturn > MAX_RETURN_ATTACK_TICKS) {
                abort();
            }
            return;
        }

        if (type == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            onHeldItemChange(new WrapperPlayClientHeldItemChange(event).getSlot());
            return;
        }

        if (CombatPackets.attackTarget(event) >= 0) {
            onAttack(System.nanoTime());
            return;
        }

        InteractionHand useHand = BlockItems.useItemHand(event);
        if (useHand != null) {
            boolean sword = BlockItems.isSwordBlock(player, useHand);
            boolean shield = BlockItems.isShieldBlock(player, useHand);
            if (player.packetStateData.isSlowedByUsingItem() && (sword || shield)) {
                if (state != State.IDLE) abort();
                blocking = true;
                blockingOffhand = useHand == InteractionHand.OFF_HAND;
                blockingShield = shield;
                blockingSlot = currentSlot;
            } else if (state == State.ON_TEMP) {
                abort();
            }
            return;
        }

        if (type == PacketType.Play.Client.PLAYER_DIGGING) {
            DiggingAction action = new WrapperPlayClientPlayerDigging(event).getAction();
            if (action == DiggingAction.RELEASE_USE_ITEM) {
                if (blocking) {
                    blocking = false;
                    lastNormalReleaseTick = tick;
                }
                if (state == State.ON_TEMP) abort();
            } else if (action == DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                onSwapOffhand();
            } else if (state == State.ON_TEMP) {
                abort();
            }
            return;
        }

        if (state == State.ON_TEMP && (type == PacketType.Play.Client.INTERACT_ENTITY
                || type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || cc.watchneko.utils.anticheat.CombatPackets.isSwing(type)
                || type == PacketType.Play.Client.CLICK_WINDOW)) {
            abort();
        }
    }

    private void onHeldItemChange(int slot) {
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

    private void onSwapOffhand() {
        // Legitimate 1.9+ offhand shield swaps without blocking bounce should not flag
        if (blockingShield && BlockItems.useHandIsNativeOffhand(player)) {
            blocking = false;
            abort();
            return;
        }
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

    private void onAttack(long now) {
        if (state == State.ON_TEMP) {
            abort();
            return;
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
            if (bounces.size() < REQUIRED_BOUNCES) return;

            int total = bounces.size();
            int tickSum = 0;
            int sameTemp = 0;
            for (Sample s : bounces) {
                tickSum += s.tempTicks();
                if (s.offhand() == offhand && s.tempSlot() == usedTemp) sameTemp++;
            }
            bounces.clear();
            flagAndAlert(String.format(Locale.ROOT, "kind=%s, bounces=%d, tempSlot=%d, avgTempTicks=%.1f, sameTemp=%d",
                    offhand ? "offhand" : "slot", total, usedTemp, (double) tickSum / total, sameTemp));
            return;
        }

        if (tick - lastNormalReleaseTick <= 3 && !bounces.isEmpty() && ++cleanAttacks >= CLEAN_DECAY_STEP) {
            cleanAttacks = 0;
            bounces.pollFirst();
        }
    }

    private void abort() {
        state = State.IDLE;
        originSlot = tempSlot = -1;
        ticksOnTemp = ticksSinceReturn = 0;
    }

    private record Sample(long nanos, boolean offhand, int tempSlot, int tempTicks) {}
}
