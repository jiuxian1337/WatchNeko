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
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClientStatus;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerHeldItemChange;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

@CheckData(
        name = "AutoBlockB",
        description = "Repeated idle hotbar or offhand bounces cancelling block before attacks",
        setback = -1
)
public final class AutoBlockB extends Check implements PacketCheck {
    private volatile Settings settings = Settings.DEFAULTS;
    private Settings appliedSettings;
    private BounceTracker tracker = new BounceTracker(Settings.DEFAULTS);
    private long lastTeleport;

    public AutoBlockB(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        int requiredBounces = clampInt(config.getIntElse("AutoBlockB.required-bounces", 4), 2, 16);
        int maxTempTicks = clampInt(config.getIntElse("AutoBlockB.max-temp-ticks", 2), 0, 5);
        int maxReturnAttackTicks = clampInt(config.getIntElse("AutoBlockB.max-return-attack-ticks", 2), 0, 5);
        long windowMs = clampLong(config.getLongElse("AutoBlockB.window-ms", 12_000L), 3_000L, 30_000L);
        settings = new Settings(
                config.getBooleanElse("AutoBlockB.enabled", true),
                requiredBounces,
                maxTempTicks,
                maxReturnAttackTicks,
                windowMs
        );
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        var type = event.getPacketType();
        if (type == PacketType.Play.Server.HELD_ITEM_CHANGE) {
            int slot = new WrapperPlayServerHeldItemChange(event).getSlot();
            if (slot >= 0 && slot <= 8) {
                tracker.onServerSlotChange(slot);
            }
        } else if (type == PacketType.Play.Server.RESPAWN
                || type == PacketType.Play.Server.OPEN_WINDOW
                || type == PacketType.Play.Server.SET_COOLDOWN) {
            tracker.onExternalReset();
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        Settings current = settings;
        if (current != appliedSettings) {
            appliedSettings = current;
            tracker = new BounceTracker(current);
        }
        if (!current.enabled() || !isDetectionEnabled()
                || player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR
                || player.inVehicle()
                || player.packetStateData.lastPacketWasTeleport
                || lastTeleport != player.lastServerTeleport
                || player.getSetbackTeleportUtil().shouldBlockMovement()) {
            lastTeleport = player.lastServerTeleport;
            tracker.onExternalReset();
            return;
        }
        if (event.isCancelled()) return;

        tracker.initSlotIfUnset(player.packetStateData.lastSlotSelected);

        long now = System.nanoTime();
        var type = event.getPacketType();

        if (isTickPacket(type)) {
            tracker.onTick(player.packetStateData.isSlowedByUsingItem());
            return;
        }

        if (type == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            int slot = new WrapperPlayClientHeldItemChange(event).getSlot();
            tracker.onHeldItemChange(slot);
            return;
        }

        if (CombatPackets.attackTarget(event) >= 0) {
            Match match = tracker.onAttack(now);
            if (match != null) {
                flagAndAlert(String.format(
                        Locale.ROOT,
                        "kind=%s, bounces=%d, tempSlot=%d, avgTempTicks=%.1f, sameTemp=%d",
                        match.kind().name().toLowerCase(Locale.ROOT),
                        match.bounces(),
                        match.lastTempSlot(),
                        match.avgTempTicks(),
                        match.sameTempSlotCount()
                ));
            }
            return;
        }

        if (type == PacketType.Play.Client.INTERACT_ENTITY) {
            // Non-attack entity interaction counts as activity on the temporary slot.
            tracker.onTempActivity();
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

        if (type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            // Non-OTHER block placement is real activity on the temporary slot.
            tracker.onTempActivity();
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

        if (type == PacketType.Play.Client.ANIMATION) {
            tracker.onSwing();
            return;
        }

        if (type == PacketType.Play.Client.CLICK_WINDOW
                || type == PacketType.Play.Client.PICK_ITEM
                || type == PacketType.Play.Client.PICK_ITEM_FROM_BLOCK
                || type == PacketType.Play.Client.PICK_ITEM_FROM_ENTITY) {
            tracker.onTempActivity();
            return;
        }

        if (type == PacketType.Play.Client.CLIENT_STATUS
                && new WrapperPlayClientClientStatus(event).getAction()
                        == WrapperPlayClientClientStatus.Action.OPEN_INVENTORY_ACHIEVEMENT) {
            tracker.onTempActivity();
        }
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    enum BounceKind {
        SLOT,
        OFFHAND
    }

    record Settings(
            boolean enabled,
            int requiredBounces,
            int maxTempTicks,
            int maxReturnAttackTicks,
            long windowMs
    ) {
        static final Settings DEFAULTS = new Settings(true, 4, 2, 2, 12_000L);
    }

    record Match(
            BounceKind kind,
            int bounces,
            int lastTempSlot,
            double avgTempTicks,
            int sameTempSlotCount
    ) {
    }

    /**
     * Tracks idle hotbar-slot or offhand-swap bounces that silently cancel blocking
     * immediately before returning to the original slot/hands to attack.
     */
    static final class BounceTracker {
        private static final int CLEAN_DECAY_STEP = 4;

        private enum State {
            IDLE,
            ON_TEMP,
            AWAITING_ATTACK
        }

        private final Settings settings;
        private final ArrayDeque<BounceSample> recentBounces = new ArrayDeque<>();

        private int currentSlot = -1;
        private boolean blocking;
        private boolean blockingOffhand;
        private boolean blockingIsShield;
        private int blockingSlot = -1;

        private State state = State.IDLE;
        private BounceKind bounceKind;
        private int originSlot = -1;
        private int tempSlot = -1;
        private int ticksOnTemp;
        private int ticksSinceReturn;

        private long currentTick;
        private long lastNormalReleaseTick = Long.MIN_VALUE;
        private int cleanUnblockAttacks;

        BounceTracker(Settings settings) {
            this.settings = settings;
        }

        void initSlotIfUnset(int slot) {
            if (currentSlot < 0 && slot >= 0 && slot <= 8) {
                currentSlot = slot;
            }
        }

        void onServerSlotChange(int slot) {
            currentSlot = slot;
            if (!blockingOffhand) {
                blocking = false;
            }
            abortPending();
        }

        void onExternalReset() {
            blocking = false;
            abortPending();
        }

        void onBlockStart(boolean offhand, boolean shield) {
            if (state == State.ON_TEMP || state == State.AWAITING_ATTACK) {
                // Using an item on the temp slot or re-blocking before attacking cancels the pending bounce.
                abortPending();
            }
            blocking = true;
            blockingOffhand = offhand;
            blockingIsShield = shield;
            blockingSlot = currentSlot;
        }

        void onBlockRelease() {
            if (blocking) {
                blocking = false;
                lastNormalReleaseTick = currentTick;
            }
            if (state == State.ON_TEMP) {
                abortPending();
            }
        }

        void onHeldItemChange(int newSlot) {
            if (newSlot < 0 || newSlot > 8 || newSlot == currentSlot) {
                return;
            }
            int prevSlot = currentSlot;
            currentSlot = newSlot;

            if (state == State.IDLE) {
                if (blocking && !blockingOffhand && prevSlot == blockingSlot) {
                    blocking = false;
                    state = State.ON_TEMP;
                    bounceKind = BounceKind.SLOT;
                    originSlot = prevSlot;
                    tempSlot = newSlot;
                    ticksOnTemp = 0;
                    ticksSinceReturn = 0;
                }
            } else if (state == State.ON_TEMP) {
                if (bounceKind == BounceKind.SLOT
                        && newSlot == originSlot
                        && ticksOnTemp <= settings.maxTempTicks()) {
                    state = State.AWAITING_ATTACK;
                    ticksSinceReturn = 0;
                } else {
                    abortPending();
                }
            } else {
                abortPending();
            }
        }

        void onSwapOffhand() {
            if (state == State.IDLE) {
                if (blocking && blockingIsShield) {
                    blocking = false;
                    state = State.ON_TEMP;
                    bounceKind = BounceKind.OFFHAND;
                    originSlot = currentSlot;
                    tempSlot = -1;
                    ticksOnTemp = 0;
                    ticksSinceReturn = 0;
                }
            } else if (state == State.ON_TEMP) {
                if (bounceKind == BounceKind.OFFHAND && ticksOnTemp <= settings.maxTempTicks()) {
                    state = State.AWAITING_ATTACK;
                    ticksSinceReturn = 0;
                } else {
                    abortPending();
                }
            } else {
                abortPending();
            }
        }

        void onSwing() {
            // Swinging while on the temporary slot means the slot was not idle;
            // swinging after returning to originSlot is normal (1.8 sends ANIMATION before ATTACK).
            if (state == State.ON_TEMP) {
                abortPending();
            }
        }

        void onTempActivity() {
            if (state == State.ON_TEMP) {
                abortPending();
            }
        }

        Match onAttack(long nowNanos) {
            if (state == State.ON_TEMP) {
                abortPending();
                return null;
            }
            if (state == State.AWAITING_ATTACK && ticksSinceReturn <= settings.maxReturnAttackTicks()) {
                BounceKind kind = bounceKind;
                int usedTempSlot = tempSlot;
                int tempTicks = ticksOnTemp;
                abortPending();

                long cutoff = nowNanos - TimeUnit.MILLISECONDS.toNanos(settings.windowMs());
                while (!recentBounces.isEmpty() && recentBounces.peekFirst().nanos() < cutoff) {
                    recentBounces.pollFirst();
                }
                recentBounces.addLast(new BounceSample(nowNanos, kind, usedTempSlot, tempTicks));
                cleanUnblockAttacks = 0;

                if (recentBounces.size() < settings.requiredBounces()) {
                    return null;
                }

                int total = recentBounces.size();
                int tempTickSum = 0;
                int sameTemp = 0;
                for (BounceSample sample : recentBounces) {
                    tempTickSum += sample.tempTicks();
                    if (sample.kind() == kind && sample.tempSlot() == usedTempSlot) {
                        sameTemp++;
                    }
                }
                recentBounces.clear();
                return new Match(kind, total, usedTempSlot, (double) tempTickSum / total, sameTemp);
            }

            if (currentTick - lastNormalReleaseTick <= 3 && !recentBounces.isEmpty()) {
                if (++cleanUnblockAttacks >= CLEAN_DECAY_STEP) {
                    cleanUnblockAttacks = 0;
                    recentBounces.pollFirst();
                }
            }
            return null;
        }

        void onTick(boolean stillSlowedByUsingItem) {
            currentTick++;
            if (!stillSlowedByUsingItem) {
                blocking = false;
            }
            if (state == State.ON_TEMP) {
                if (++ticksOnTemp > settings.maxTempTicks()) {
                    abortPending();
                }
            } else if (state == State.AWAITING_ATTACK) {
                if (++ticksSinceReturn > settings.maxReturnAttackTicks()) {
                    abortPending();
                }
            }
        }

        private void abortPending() {
            state = State.IDLE;
            bounceKind = null;
            originSlot = -1;
            tempSlot = -1;
            ticksOnTemp = 0;
            ticksSinceReturn = 0;
        }

        private record BounceSample(long nanos, BounceKind kind, int tempSlot, int tempTicks) {
        }
    }
}
