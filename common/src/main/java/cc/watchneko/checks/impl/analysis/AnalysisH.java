package cc.watchneko.checks.impl.analysis;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.analysis.aim.AimHeuristicGate;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.aim.AimTargetTraceUtil;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.lists.EvictingList;
import cc.watchneko.utils.math.MathUtil;
import cc.watchneko.utils.math.Simplification;
import cc.watchneko.utils.math.Vector3dm;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Scores isolated large yaw deltas near an attack, corroborated by MoveFix (silent strafe
 * direction preservation across a yaw snap) and target raycast acquisition.
 * Position changes without a look update supply a zero yaw sample through
 * {@link RotationCheck#onNoRotation()}.
 */
@CheckData(
        name = "AnalysisH",
        configName = "AnalysisH",
        description = "isolated large yaw turn alongside an attack",
        decay = 0.05
)
public final class AnalysisH extends Check implements RotationCheck {

    private static final double HUGE_ROTATION = 35.0;
    private static final double MOVEFIX_ROTATION = 25.0;
    private static final double SMALL_NEIGHBOUR = 1.2;
    private static final double MOVEFIX_NEIGHBOUR = 2.0;
    private static final float MAX_MOVEFIX_HEADING_DRIFT = 22.5f;
    private static final long MAX_GAP = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long COMBAT_IDLE = TimeUnit.MILLISECONDS.toNanos(3500);

    private final List<Sample> samples = new EvictingList<>(3);
    private volatile float bufferLimit = 3.0f;
    private volatile int resetAfterTicks = 2500;
    private volatile long mitigateDamageMs = 0L;

    private Sample candidateCentre;
    private double candidateNeighbours;
    private long attackSequence = -1;
    private long attackTime;
    private int attackTargetId = -1;
    private double lastHash;
    private float factorBuffer;
    private int ticksToReset;

    private int prevStrafe;
    private int prevForward;
    private float prevInputYaw;
    private boolean hasPrevInput;

    public AnalysisH(final PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(final ConfigManager config) {
        bufferLimit = (float) config.getDoubleElse("AnalysisH.buffer", 3.0);
        resetAfterTicks = config.getIntElse("AnalysisH.ticks-to-reset", 2500);
        mitigateDamageMs = Math.max(0L, config.getLongElse("AnalysisH.mitigate-damage-ms", 0L));
    }

    @Override
    public void process(final RotationUpdate update) {
        if (AimHeuristicGate.dropRotation(player, update) || !canSample()) {
            resetWindow();
            return;
        }
        float fromYaw = update.getFrom().getYaw();
        float fromPitch = update.getFrom().getPitch();
        float toYaw = update.getTo().getYaw();
        float toPitch = update.getTo().getPitch();
        double yaw = Math.abs(MathUtil.getAngleDifference(toYaw, fromYaw));
        sample(new Sample(
                Simplification.scaleVal(yaw, 2),
                fromYaw, fromPitch, toYaw, toPitch,
                player.x, player.y + player.getEyeHeight(), player.z,
                player.rotationSequence.position(),
                System.nanoTime(),
                true
        ));
    }

    @Override
    public void onNoRotation() {
        if (AimHeuristicGate.blocksNoRotation(player) || !canSample()) {
            resetWindow();
            return;
        }
        sample(new Sample(
                0.0,
                player.xRot, player.yRot, player.xRot, player.yRot,
                player.x, player.y + player.getEyeHeight(), player.z,
                player.rotationSequence.position(),
                System.nanoTime(),
                false
        ));
    }

    public void onPredictionComplete(final PredictionComplete complete) {
        if (!canSample() || !complete.isChecked() || complete.getData().isTeleport()
                || player.inVehicle() || player.isFlying || player.isGliding) {
            hasPrevInput = false;
            return;
        }
        Vector3dm input = getInferredInput(player);
        if (input == null) {
            hasPrevInput = false;
            return;
        }
        int strafe = quantizeInput(input.getX());
        int forward = quantizeInput(input.getZ());
        float currentYaw = player.xRot;

        if (hasPrevInput && (strafe != 0 || forward != 0) && (prevStrafe != 0 || prevForward != 0)
                && (strafe != prevStrafe || forward != prevForward)) {
            float yawTurn = Math.abs(MathUtil.getAngleDifference(currentYaw, prevInputYaw));
            if (yawTurn >= MOVEFIX_ROTATION) {
                double prevHeading = worldHeading(prevStrafe, prevForward, prevInputYaw);
                double currHeading = worldHeading(strafe, forward, currentYaw);
                if (Math.abs(MathUtil.getAngleDifference((float) currHeading, (float) prevHeading)) < MAX_MOVEFIX_HEADING_DRIFT) {
                    markLatestSampleMoveFix(player.rotationSequence.position());
                }
            }
        }

        prevStrafe = strafe;
        prevForward = forward;
        prevInputYaw = currentYaw;
        hasPrevInput = true;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled()) return;
        int targetId = CombatPackets.attackTarget(event);
        if (targetId < 0) return;
        if (AimHeuristicGate.blocksNoRotation(player) || !canSample() || player.inVehicle()) {
            resetWindow();
            return;
        }
        long now = System.nanoTime();
        if (attackSequence >= 0 && now - attackTime > COMBAT_IDLE) resetBuffer();
        attackSequence = player.rotationSequence.position();
        attackTime = now;
        attackTargetId = targetId;
        score(now);
    }

    private boolean canSample() {
        return isEnabled() && !isExemptPermission() && !player.disableGrim;
    }

    private void markLatestSampleMoveFix(long sequence) {
        if (samples.isEmpty()) return;
        Sample latest = samples.get(samples.size() - 1);
        if (latest.realRotation && latest.sequence == sequence) {
            latest.moveFix = true;
        }
    }

    private void sample(Sample current) {
        if (!samples.isEmpty()) {
            Sample previous = samples.get(samples.size() - 1);
            if (current.time - previous.time > MAX_GAP) clearSamples();
            else if (current.yaw == 0.0 && previous.yaw == 0.0) return;
        }
        samples.add(current);
        candidateCentre = null;
        if (samples.size() != 3) return;

        Sample left = samples.get(0);
        Sample centre = samples.get(1);
        double right = samples.get(2).yaw;
        double hash = left.yaw + centre.yaw + right + (centre.moveFix ? 1000.0 : 0.0);
        if (hash == lastHash) return;
        lastHash = hash;

        boolean moveFixSnap = centre.moveFix && centre.yaw > MOVEFIX_ROTATION
                && left.yaw < MOVEFIX_NEIGHBOUR && right < MOVEFIX_NEIGHBOUR;
        if (!moveFixSnap && centre.yaw <= HUGE_ROTATION) {
            if (++ticksToReset >= resetAfterTicks) resetBuffer();
            return;
        }
        boolean isolated = left.yaw < SMALL_NEIGHBOUR && right < SMALL_NEIGHBOUR;
        boolean repeatedLarge = (left.yaw == centre.yaw || left.yaw == right || centre.yaw == right)
                && Math.max(centre.yaw, Math.max(left.yaw, right)) > 70.0
                && Math.min(left.yaw, right) < SMALL_NEIGHBOUR;
        if (moveFixSnap || isolated || repeatedLarge) {
            candidateCentre = centre;
            candidateNeighbours = left.yaw + right;
        }
        score(current.time);
    }

    private void score(long now) {
        Sample centre = candidateCentre;
        if (centre == null || attackSequence < 0) return;
        // The attack can precede the look packet or follow it before the next look update.
        if (attackSequence < centre.sequence - 1 || attackSequence > centre.sequence
                || Math.abs(attackTime - centre.time) > MAX_GAP || now - centre.time > MAX_GAP) return;

        double neighbours = candidateNeighbours;
        candidateCentre = null;
        double yaw = centre.yaw;
        boolean targetAcquired = didAcquireAttackedTarget(centre);

        float weight = yaw > 160.0 ? 3.0f : yaw < 60.0 ? 1.0f : 2.0f;
        if (centre.moveFix) weight *= 2.0f;
        if (targetAcquired) weight *= 1.5f;
        weight = Math.min(4.5f, weight);

        float limit = bufferLimit;
        factorBuffer += weight;
        if (factorBuffer < limit) return;
        factorBuffer = Math.max(0.0f, limit - 1.0f);

        StringBuilder details = new StringBuilder("factor analysis (")
                .append(yaw).append('/').append(Simplification.scaleVal(neighbours, 2)).append(')');
        if (centre.moveFix && targetAcquired) {
            details.append(" [movefix, acquired]");
        } else if (centre.moveFix) {
            details.append(" [movefix]");
        } else if (targetAcquired) {
            details.append(" [acquired]");
        }
        if (flagAndAlert(details.toString()) && mitigateDamageMs > 0L) {
            player.mitigateDamage(mitigateDamageMs);
        }
    }

    private boolean didAcquireAttackedTarget(Sample centre) {
        if (!centre.realRotation || attackTargetId < 0) return false;
        PacketEntity target = player.compensatedEntities.getEntity(attackTargetId);
        if (target == null || target.type != EntityTypes.PLAYER || !target.canHit() || target.isDead) {
            return false;
        }
        SimpleCollisionBox box = AimTargetTraceUtil.getTargetBox(target);
        if (AimTargetTraceUtil.horizontalCenterDistance(player, box) > 6.0) {
            return false;
        }
        boolean hitBefore = AimTargetTraceUtil.rayHitsBox(
                player, centre.originX, centre.eyeY, centre.originZ,
                centre.fromYaw, centre.fromPitch, box, 6.0, 0.15);
        if (hitBefore) return false;
        return AimTargetTraceUtil.rayHitsBox(
                player, centre.originX, centre.eyeY, centre.originZ,
                centre.toYaw, centre.toPitch, box, 6.0, 0.15);
    }

    private static int quantizeInput(double axis) {
        if (axis > 0.1) return 1;
        if (axis < -0.1) return -1;
        return 0;
    }

    private static double worldHeading(int strafe, int forward, float yaw) {
        double rad = Math.toRadians(yaw);
        double sin = Math.sin(rad);
        double cos = Math.cos(rad);
        double wx = strafe * cos - forward * sin;
        double wz = forward * cos + strafe * sin;
        return Math.toDegrees(Math.atan2(wz, wx));
    }

    private void resetWindow() {
        clearSamples();
        resetBuffer();
        attackSequence = -1;
        attackTargetId = -1;
        hasPrevInput = false;
    }

    private void clearSamples() {
        samples.clear();
        candidateCentre = null;
        lastHash = 0;
    }

    private void resetBuffer() {
        ticksToReset = 0;
        factorBuffer = 0;
    }

    private static final class Sample {
        final double yaw;
        final float fromYaw;
        final float fromPitch;
        final float toYaw;
        final float toPitch;
        final double originX;
        final double eyeY;
        final double originZ;
        final long sequence;
        final long time;
        final boolean realRotation;
        boolean moveFix;

        Sample(double yaw, float fromYaw, float fromPitch, float toYaw, float toPitch,
               double originX, double eyeY, double originZ, long sequence, long time, boolean realRotation) {
            this.yaw = yaw;
            this.fromYaw = fromYaw;
            this.fromPitch = fromPitch;
            this.toYaw = toYaw;
            this.toPitch = toPitch;
            this.originX = originX;
            this.eyeY = eyeY;
            this.originZ = originZ;
            this.sequence = sequence;
            this.time = time;
            this.realRotation = realRotation;
        }
    }
}
