package cc.watchneko.checks.impl.aim;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.aim.AimTargetTraceUtil;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.MathUtil;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@CheckData(
        name = "AimI",
        configName = "AimI",
        description = "High turn or off-center aim paired with abnormally low miss rate",
        decay = 0.05
)
public final class AimI extends Check implements RotationCheck {
    private static final int REQUIRED_ROTATION_SAMPLES = 20;
    private static final int MIN_ATTACKS = 15;
    private static final long LEGACY_ATTACK_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(600);
    private static final long MODERN_ATTACK_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(1250);
    private static final long DIG_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    private static final long SLOT_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private volatile long mitigateDamageMs = 3000L;

    private PacketEntity trackedTarget;
    private UUID world;
    private long lastTeleport;
    private SimpleCollisionBox lastLocations;
    private int movingTicksRemaining;

    private boolean digging;
    private long lastDigEndNanos;
    private long lastSlotSwitchNanos;
    private long lastAttackNanos;
    private boolean attackedSinceLastRotation;
    private boolean countedLegacySwing;
    private boolean ignoreNextModernSwing;

    private int attacks;
    private int extraSwings;
    private int rotationSamples;
    private double turnSum;
    private double offsetSum;
    private double checkBuffer;

    public AimI(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        mitigateDamageMs = Math.max(0L, config.getLongElse("AimI.mitigate-damage-ms", 3000L));
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || event.isCancelled()) return;

        long now = System.nanoTime();
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            DiggingAction action = new WrapperPlayClientPlayerDigging(event).getAction();
            if (action == DiggingAction.START_DIGGING) {
                digging = true;
                countedLegacySwing = false;
            } else if (action == DiggingAction.CANCELLED_DIGGING || action == DiggingAction.FINISHED_DIGGING) {
                digging = false;
                lastDigEndNanos = now;
                countedLegacySwing = false;
            }
            return;
        }
        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            lastSlotSwitchNanos = now;
            countedLegacySwing = false;
            return;
        }

        int targetId = CombatPackets.attackTarget(event);
        if (targetId >= 0) {
            handleAttack(targetId, now);
            return;
        }
        if (CombatPackets.isMainHandSwing(event)) {
            handleSwing(now);
        }
    }

    private void handleAttack(int targetId, long now) {
        PacketEntity entity = player.compensatedEntities.getEntity(targetId);
        if (entity == null || entity.type != EntityTypes.PLAYER || !entity.canHit()
                || entity.isDead || entity.riding != null) {
            countedLegacySwing = false;
            return;
        }
        if (entity != trackedTarget) {
            resetWindow();
            trackedTarget = entity;
            lastLocations = null;
            movingTicksRemaining = 0;
        }

        boolean legacy = isLegacyClient();
        boolean activeFight = lastAttackNanos != 0L && now - lastAttackNanos <= attackWindowNanos(legacy);
        attackedSinceLastRotation = true;
        lastAttackNanos = now;

        if (activeFight && canSampleCombat(entity, now)) {
            attacks++;
            if (!legacy || countedLegacySwing) {
                extraSwings--;
            }
            ignoreNextModernSwing = false;
        } else if (!legacy) {
            ignoreNextModernSwing = true;
        }
        countedLegacySwing = false;
    }

    private void handleSwing(long now) {
        boolean legacy = isLegacyClient();
        if (!legacy && ignoreNextModernSwing) {
            ignoreNextModernSwing = false;
            return;
        }
        if (digging || now - lastDigEndNanos < DIG_GRACE_NANOS || now - lastSlotSwitchNanos < SLOT_GRACE_NANOS) {
            countedLegacySwing = false;
            return;
        }
        boolean sampled = trackedTarget != null
                && lastAttackNanos != 0L
                && now - lastAttackNanos <= attackWindowNanos(legacy)
                && canSampleCombat(trackedTarget, now);
        if (legacy) {
            countedLegacySwing = sampled;
        }
        if (sampled) {
            extraSwings++;
        }
    }

    @Override
    public void process(RotationUpdate update) {
        if (!isDetectionEnabled()
                || player.gamemode != GameMode.SURVIVAL && player.gamemode != GameMode.ADVENTURE
                || player.inVehicle() || player.isFlying || player.isGliding) {
            resetAll();
            return;
        }

        UUID currentWorld = player.getWorldUID();
        if (currentWorld == null || !currentWorld.equals(world) || lastTeleport != player.lastServerTeleport) {
            resetAll();
            world = currentWorld;
            lastTeleport = player.lastServerTeleport;
        }

        boolean wasAttackRotation = attackedSinceLastRotation;
        attackedSinceLastRotation = false;

        PacketEntity target = trackedTarget;
        if (world == null || target == null || !AimTargetTraceUtil.canSample(player, update, target)
                || target.hasPendingMovement() || !player.isTickingReliablyFor(3)) {
            return;
        }

        SimpleCollisionBox locations = target.getPossibleLocationBoxes();
        if (lastLocations != null) {
            if (AimTargetTraceUtil.centerDistance(locations, lastLocations) >= 0.04) {
                movingTicksRemaining = 3;
            } else if (movingTicksRemaining > 0) {
                movingTicksRemaining--;
            }
        }
        lastLocations = locations.copy();

        if (!wasAttackRotation || movingTicksRemaining <= 0) {
            return;
        }
        double distance = AimTargetTraceUtil.horizontalCenterDistance(player, locations);
        if (!AimTargetTraceUtil.hasNarrowTarget(locations, distance)) {
            return;
        }

        float deltaYaw = Math.abs(MathUtil.getAngleDifference(update.getTo().getYaw(), update.getFrom().getYaw()));
        if (deltaYaw <= 5.0f || !Float.isFinite(deltaYaw)) {
            return;
        }

        float offset = AimTargetTraceUtil.angleToCenter(player, update.getTo().getYaw(), locations);
        if (!Float.isFinite(offset)) {
            return;
        }

        turnSum += deltaYaw;
        offsetSum += offset;
        if (++rotationSamples >= REQUIRED_ROTATION_SAMPLES) {
            evaluateWindow();
        }
    }

    private void evaluateWindow() {
        int attackCount = attacks;
        int missCount = extraSwings;
        double avgTurn = turnSum / rotationSamples;
        double avgOffset = offsetSum / rotationSamples;
        resetWindow();

        if (attackCount < MIN_ATTACKS) {
            return;
        }

        double missRate = Math.max(0.0, (missCount / (double) attackCount) * 100.0);
        double threshold = isLegacyClient() ? 10.0 : 12.0;
        if (missRate < 5.0 && (avgTurn > threshold || avgOffset > threshold)) {
            if (++checkBuffer >= 2.0) {
                checkBuffer = 0.5;
                String details = String.format(Locale.ROOT, "miss=%.1f%% turn=%.1f off=%.1f", missRate, avgTurn, avgOffset);
                if (flagAndAlert(details) && mitigateDamageMs > 0L) {
                    player.mitigateDamage(mitigateDamageMs);
                }
            }
        } else {
            checkBuffer = Math.max(0.0, checkBuffer - 0.35);
        }
    }

    private boolean canSampleCombat(PacketEntity entity, long now) {
        if (player.gamemode != GameMode.SURVIVAL && player.gamemode != GameMode.ADVENTURE) return false;
        if (player.inVehicle() || player.isFlying || player.isGliding) return false;
        if (digging || now - lastDigEndNanos < DIG_GRACE_NANOS) return false;
        if (movingTicksRemaining <= 0 || !entity.canHit() || entity.isDead || entity.riding != null) return false;
        SimpleCollisionBox locations = entity.getPossibleLocationBoxes();
        double distance = AimTargetTraceUtil.horizontalCenterDistance(player, locations);
        return distance >= 1.0 && distance <= 6.0;
    }

    private boolean isLegacyClient() {
        return player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8);
    }

    private static long attackWindowNanos(boolean legacy) {
        return legacy ? LEGACY_ATTACK_WINDOW_NANOS : MODERN_ATTACK_WINDOW_NANOS;
    }

    private void resetWindow() {
        attacks = 0;
        extraSwings = 0;
        rotationSamples = 0;
        turnSum = 0.0;
        offsetSum = 0.0;
        countedLegacySwing = false;
        ignoreNextModernSwing = false;
    }

    private void resetAll() {
        resetWindow();
        trackedTarget = null;
        lastLocations = null;
        movingTicksRemaining = 0;
        lastAttackNanos = 0L;
        attackedSinceLastRotation = false;
        digging = false;
        checkBuffer = 0.0;
    }
}
