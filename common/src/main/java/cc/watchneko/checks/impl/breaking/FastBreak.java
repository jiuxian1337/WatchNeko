package cc.watchneko.checks.impl.breaking;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.BlockBreakCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.nmsutil.BlockBreakSpeed;
import cc.watchneko.utils.reflection.ViaVersionUtil;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityAnimation;

import java.util.Set;

// Based loosely off of Hawk BlockBreakSpeedSurvival
// Also based loosely off of NoCheatPlus FastBreak
// Also based off minecraft wiki: https://minecraft.wiki/w/Breaking#Instant_breaking
@CheckData(name = "FastBreak", description = "Breaking blocks too quickly")
public class FastBreak extends Check implements BlockBreakCheck {

    // MultiPlayerGameMode#continueDestroyBlock waits this many ticks after each STOP before progressing again
    private static final int DESTROY_DELAY_TICKS = 5;
    private static final double MILLISECONDS_PER_TICK = 50.0;
    private static final double NANOS_PER_TICK = 50_000_000.0;
    private static final double BALANCE_THRESHOLD_MS = 1000.0;

    // For some reason these states flag and I don't know why.
    // Better to just exempt to not annoy legit players.
    private static final Set<StateType> EXEMPT_STATES = Set.of();
    private final boolean clientOlderThanServer = PacketEvents.getAPI().getServerManager().getVersion().getProtocolVersion() > player.getClientVersion().getProtocolVersion();
    // The block the player is currently breaking
    Vector3i targetBlockPosition = null;
    StateType targetBlockType = null;
    boolean awaitingSwing = false;
    // The maximum amount of damage the player deals to the block
    double maximumBlockDamage = 0;
    // Client ticks counted by CLIENT_TICK_END (1.21.2+) or tick flying packets (<= 1.21.1)
    long clientTicks = 0;
    // The client tick and transaction clock the next FINISH is timed from
    long startTick = 0;
    long startClockNanos = 0;
    // Swings received after START within its own client tick
    int startTickSwings = 0;
    // Remaining destroyDelay ticks the client must wait out from startTick
    double startDestroyDelay = 0;
    long lastStopTick = 0;
    long lastStopClockNanos = 0;
    boolean receivedStop = false;
    // Tracks server-sent swing animations so client echoes are not counted as player swings
    int serverSwingEchoTransaction = Integer.MIN_VALUE;
    // Preserved across FINISHED_DIGGING reset for CheckManagerListener's post-hook consumers
    Vector3i lastFinishedPosition = null;
    boolean lastFinishedNonInstant = false;
    // The buffer to this check (ms)
    double blockBreakBalance = 0;

    public FastBreak(PlayerData playerData) {
        super(playerData);
    }

    /** ClientPacketListener#handleLogin / respawn resets MultiPlayerGameMode's destroyDelay and target. */
    public void resetDestroyDelay() {
        receivedStop = false;
        lastStopTick = 0;
        lastStopClockNanos = 0;
        clearTarget();
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.ENTITY_ANIMATION) {
            WrapperPlayServerEntityAnimation animation = new WrapperPlayServerEntityAnimation(event);
            if (animation.getEntityId() == player.entityID
                    && (animation.getType() == WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_MAIN_ARM
                    || animation.getType() == WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_OFF_HAND)) {
                serverSwingEchoTransaction = player.lastTransactionSent.get();
            }
        }
    }

    @Override
    public void onBlockBreak(BlockBreak blockBreak) {
        if (blockBreak.block == null) {
            clearTarget();
            return;
        }

        if (blockBreak.action == DiggingAction.START_DIGGING) {
            if (blockBreak.isCancelled()) return;

            WrappedBlockState block = resolveClientBlock(blockBreak.block);
            if (block == null || block.getType() == StateTypes.AIR || EXEMPT_STATES.contains(block.getType())) {
                clearTarget();
                return;
            }

            double startDamage = BlockBreakSpeed.getBlockDamage(player, block);
            // From 1.14.4 onward an instant break leaves the client's previous mining position intact.
            if (startDamage >= 1.0) {
                if (player.getClientVersion().isOlderThan(ClientVersion.V_1_14_4)) {
                    clearTarget();
                }
                return;
            }

            long nowClock = player.getPlayerClockAtLeast();
            targetBlockPosition = blockBreak.position;
            targetBlockType = block.getType();
            awaitingSwing = false;
            maximumBlockDamage = startDamage;
            startDestroyDelay = receivedStop ? computeRemainingDestroyDelay(nowClock) : 0.0;
            startTick = clientTicks;
            startClockNanos = nowClock;
            startTickSwings = 0;
            return;
        }

        if (targetBlockPosition == null || !targetBlockPosition.equals(blockBreak.position)) {
            if (blockBreak.action == DiggingAction.FINISHED_DIGGING) {
                lastFinishedPosition = null;
                lastFinishedNonInstant = false;
            }
            return;
        }

        if (blockBreak.action == DiggingAction.CANCELLED_DIGGING) {
            // Looking back at the same block on 1.14.4+ can resume mining without another START.
            awaitingSwing = true;
            maximumBlockDamage = 0;
            startTick = clientTicks;
            startClockNanos = player.getPlayerClockAtLeast();
            startTickSwings = 0;
            startDestroyDelay = 0.0;
            return;
        }

        if (blockBreak.action != DiggingAction.FINISHED_DIGGING) {
            return;
        }

        WrappedBlockState finishedBlock = resolveClientBlock(blockBreak.block);
        if (finishedBlock == null || finishedBlock.getType() == StateTypes.AIR) {
            lastFinishedPosition = null;
            lastFinishedNonInstant = false;
            return;
        }

        boolean sameBlock = targetBlockType == null || finishedBlock.getType() == targetBlockType;
        if (sameBlock) {
            // Refresh once more on FINISH so same-tick state transitions (e.g. landing onGround) are included.
            maximumBlockDamage = Math.max(maximumBlockDamage, BlockBreakSpeed.getBlockDamage(player, finishedBlock));
            lastFinishedPosition = blockBreak.position;
            lastFinishedNonInstant = maximumBlockDamage > 0 && maximumBlockDamage < 1;
            scoreFinish(blockBreak);
        } else {
            // Vanilla continues at the same position across a server replacement.
            targetBlockType = finishedBlock.getType();
            lastFinishedPosition = blockBreak.position;
            lastFinishedNonInstant = false;
        }

        long nowClock = player.getPlayerClockAtLeast();
        lastStopTick = clientTicks;
        lastStopClockNanos = nowClock;
        receivedStop = true;
        maximumBlockDamage = 0;
        startTickSwings = 0;

        // Since 1.14.4 a restored block at the same position can be mined again without another START.
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_14_4)) {
            startTick = clientTicks;
            startClockNanos = nowClock;
            startDestroyDelay = DESTROY_DELAY_TICKS;
            awaitingSwing = false;
        } else {
            clearTarget();
        }
    }

    private void scoreFinish(BlockBreak blockBreak) {
        if (player.serverTickFrozen) {
            blockBreakBalance = Math.min(blockBreakBalance, 0);
            return;
        }
        double tickMillis = player.getTickNanos() / 1_000_000.0;
        double elapsedTicks = computeElapsedTicks(startTick, startClockNanos, player.getPlayerClockAtLeast());
        // Minecraft#startAttack swings once after START; continueAttack swings again in the same tick only
        // when continueDestroyBlock ran. 1.8 ViaVersion can reorder ANIMATION, so grant the 1-tick credit there.
        double startTickCredit = (player.getClientVersion().isOlderThan(ClientVersion.V_1_9) || startTickSwings >= 2) ? 1.0 : 0.0;
        double predictedTicks = progressTicks((float) maximumBlockDamage) + startDestroyDelay - startTickCredit;
        double diff = (predictedTicks - elapsedTicks) * tickMillis;

        clampBalance();

        if (diff < 25) { // Reduce buffer if "close enough"
            blockBreakBalance *= 0.9;
        } else { // Otherwise, increase buffer
            blockBreakBalance += diff;
        }

        if (blockBreakBalance > BALANCE_THRESHOLD_MS) { // If more than a second of advantage
            if (flagAndAlert("diff=" + diff + "ms, balance=" + blockBreakBalance + "ms, type=" + blockBreak.block.getType()) && shouldModifyPackets()) {
                blockBreak.cancel();
            }
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled()) return;

        PacketTypeCommon type = event.getPacketType();
        if (player.supportsEndTick()) {
            if (type == PacketType.Play.Client.CLIENT_TICK_END) {
                clientTicks++;
            }
        } else if (isTickPacket(type)) {
            clientTicks++;
        }

        if (targetBlockPosition == null) return;

        boolean isAnimation = cc.watchneko.utils.anticheat.CombatPackets.isSwing(type);
        boolean supportsAnimation = player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_9);

        if (isAnimation && player.lastTransactionReceived.get() > serverSwingEchoTransaction) {
            if (clientTicks == startTick) {
                startTickSwings++;
            }
            if (awaitingSwing && supportsAnimation) {
                // Resume after CANCELLED_DIGGING when the client swings at the same block again.
                startTick = Math.max(0L, clientTicks - 1);
                startClockNanos = player.getPlayerClockAtLeast() - player.getTickNanos();
                startTickSwings = 1;
                awaitingSwing = false;
            }
        }

        if (awaitingSwing && supportsAnimation && !isAnimation) {
            return;
        }

        // Listen for both flying packets (catches landing onGround before next animation) and animations (1.9+).
        if (WrapperPlayClientPlayerFlying.isFlying(type) || (supportsAnimation && isAnimation)) {
            var state = player.compensatedWorld.getKnownBlock(targetBlockPosition);
            if (state == null) {
                clearTarget();
                return;
            }
            WrappedBlockState clientBlock = resolveClientBlock(state);
            if (clientBlock != null && (targetBlockType == null || clientBlock.getType() == targetBlockType)) {
                maximumBlockDamage = Math.max(maximumBlockDamage, BlockBreakSpeed.getBlockDamage(player, clientBlock));
            }
        }
    }

    public boolean tracksNonInstantBreak(BlockBreak block) {
        if (block.action == DiggingAction.FINISHED_DIGGING) {
            return lastFinishedNonInstant && block.position.equals(lastFinishedPosition);
        }
        return block.position.equals(targetBlockPosition) && maximumBlockDamage > 0 && maximumBlockDamage < 1;
    }

    private WrappedBlockState resolveClientBlock(WrappedBlockState serverBlock) {
        if (!ViaVersionUtil.isAvailable) {
            // Exempt all blocks that do not exist in the player version
            final WrappedBlockState defaultState = WrappedBlockState.getDefaultState(player.getClientVersion(), serverBlock.getType());
            if (defaultState.getType() == StateTypes.AIR || EXEMPT_STATES.contains(defaultState.getType())) {
                return null;
            }
            return serverBlock;
        }
        // If client is older than the server, fetch block client actually sees from via
        return clientOlderThanServer
                ? WrappedBlockState.getByGlobalId(player.getClientVersion(), player.getViaTranslatedClientBlockID(serverBlock.getGlobalId()))
                : serverBlock;
    }

    private double computeElapsedTicks(long fromTick, long fromClockNanos, long nowClockNanos) {
        double tickDelta = Math.max(0L, clientTicks - fromTick);
        if (!player.canSkipTicks()) {
            return tickDelta;
        }
        // 1.9-1.21.1 clients can skip flying packets while standing still (including during destroyDelay).
        // Fall back to transaction-paced player clock (immune to outbound packet bursts/blink) as a floor.
        double clockDelta = Math.max(0.0, (nowClockNanos - fromClockNanos) / (double) player.getTickNanos());
        return Math.max(tickDelta, clockDelta);
    }

    private double computeRemainingDestroyDelay(long nowClockNanos) {
        double sinceStop = computeElapsedTicks(lastStopTick, lastStopClockNanos, nowClockNanos);
        return GrimMath.clamp(DESTROY_DELAY_TICKS + 1 - sinceStop, 0.0, DESTROY_DELAY_TICKS);
    }

    private void clearTarget() {
        targetBlockPosition = null;
        targetBlockType = null;
        awaitingSwing = false;
        maximumBlockDamage = 0;
        startTickSwings = 0;
    }

    /**
     * Simulates vanilla MultiPlayerGameMode#continueDestroyBlock adding float {@code progress}
     * to float {@code destroyProgress} until it reaches 1.0F, or infinity when it never does.
     */
    static double progressTicks(float progress) {
        if (!(progress > 0.0F)) return Double.POSITIVE_INFINITY;
        float destroyProgress = 0.0F;
        long ticks = 0;
        while (destroyProgress < 1.0F) {
            float next = destroyProgress + progress;
            if (next == destroyProgress) return Double.POSITIVE_INFINITY;
            ticks++;
            // Past one sum inside a binade, every sum that stays below the binade's top rounds by the same step
            int exponent = Math.getExponent(next);
            float after = next + progress;
            if (exponent == Math.getExponent(destroyProgress) && exponent == Math.getExponent(after)) {
                float ulp = Math.ulp(next);
                long gap = (long) ((Math.scalb(1.0F, exponent + 1) - next) / ulp);
                long step = (long) ((after - next) / ulp);
                if (step > 0) {
                    long steps = (gap - 1) / step;
                    next += steps * step * ulp;
                    ticks += steps;
                }
            }
            destroyProgress = next;
        }
        return ticks;
    }

    private void clampBalance() {
        double balance = Math.max(BALANCE_THRESHOLD_MS, player.getTransactionPing());
        blockBreakBalance = GrimMath.clamp(blockBreakBalance, -balance, balance); // Clamp not Math.max in case other logic changes
    }
}
