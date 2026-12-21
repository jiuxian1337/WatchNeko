package cc.watchneko.checks.impl.scaffolding;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.math.MathUtil;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@CheckData(name = "ScaffoldG", description = "Repeated aim corrections during same-Y bridging", setback = -1)
public final class ScaffoldG extends ScaffoldCheck {
    private static final long MAX_GAP = TimeUnit.SECONDS.toNanos(1);
    private static final int WINDOW = 8, STRIDE = 2;
    private static final double MAX_TURN = 35;
    private final ArrayDeque<Snapshot> samples = new ArrayDeque<>(WINDOW);
    private final Map<Long, Snapshot> pending = new HashMap<>();
    private final Axis yaw = new Axis(), pitch = new Axis();
    private boolean reversed, tracked;
    private Snapshot lastRequest;
    private long generation, confirmedId;
    private volatile boolean reloadPending;

    public ScaffoldG(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        super.onReload(config);
        reloadPending = true; // Apply on the packet thread.
    }

    boolean isTracking() {
        return isDetectionEnabled();
    }

    boolean isBridgePlacement(BlockPlace place, Vector3i placed) {
        double height = player.y - placed.y;
        double dx = player.x - (placed.x + 0.5);
        double dz = player.z - (placed.z + 0.5);
        return isTracking() && !place.replaceClicked && place.position.y == placed.y && place.material.isSolid()
                && height >= 1.0 && height <= 2.6 && dx * dx + dz * dz <= 4.0;
    }

    @Override
    public void process(RotationUpdate update) {
        if (lastRequest == null) return;
        var state = player.packetStateData;
        if (reloadPending || !isTracking() || player.ignoreNextRotation || state.lastPacketWasTeleport
                || state.horseInteractCausedForcedRotation) {
            reset();
            return;
        }
        if (state.lastPacketWasOnePointSeventeenDuplicate) return;
        float deltaYaw = MathUtil.getAngleDifference(update.getTo().getYaw(), update.getFrom().getYaw());
        float from = update.getFrom().getPitch(), to = update.getTo().getPitch();
        float deltaPitch = to - from;
        boolean largeYaw = Math.abs(deltaYaw) >= 60;
        if (!Float.isFinite(deltaYaw) || !Float.isFinite(deltaPitch) || Math.abs(deltaPitch) >= MAX_TURN
                || (largeYaw && !nearVerticalTurn(from, to, deltaYaw))) {
            reset();
            return;
        }
        if (largeYaw) yaw.endRun();
        else recordTurn(yaw, deltaYaw);
        recordTurn(pitch, deltaPitch);
    }

    // Passing directly over the target can flip yaw without a large change in sight direction.
    private static boolean nearVerticalTurn(float from, float to, float deltaYaw) {
        float steepest = Math.max(from, to);
        if (steepest < 78 || steepest > 90) return false;
        double a = Math.toRadians(from), b = Math.toRadians(to);
        double dot = Math.sin(a) * Math.sin(b) + Math.cos(a) * Math.cos(b) * Math.cos(Math.toRadians(deltaYaw));
        return dot > Math.cos(Math.toRadians(MAX_TURN));
    }

    private void recordTurn(Axis axis, float delta) {
        if (Math.abs(delta) < 0.15F) return;
        if (delta > 0) axis.positive += delta;
        else axis.negative -= delta;
        if (axis.run * delta < 0) {
            axis.canReverse = Math.abs(axis.run) >= 0.8;
            axis.canTrack = axis.steps >= 2 && Math.abs(axis.run) >= 1.2;
            axis.steps = 0;
            axis.run = 0;
        }
        // Count a gradual reversal only in the interval where it crosses the threshold.
        double before = Math.abs(axis.run);
        axis.run += delta;
        axis.steps++;
        double after = Math.abs(axis.run);
        reversed |= axis.canReverse && before < 0.5 && after >= 0.5;
        tracked |= axis.canTrack && before < 1.0 && after >= 1.0;
    }

    // Direction runs can cross placement boundaries.
    private void finishInterval() {
        yaw.positive = yaw.negative = pitch.positive = pitch.negative = 0;
        reversed = tracked = false;
    }

    void expire(long now) {
        if (lastRequest != null && now - lastRequest.nanos > MAX_GAP) reset();
    }

    Snapshot onRequest(long id, Vector3i placed, long now, boolean eligible) {
        pending.values().removeIf(snapshot -> now - snapshot.nanos > MAX_GAP);
        if (!eligible) {
            reset();
            return null;
        }
        if (reloadPending || (lastRequest != null && !lastRequest.connects(placed, now))) reset();
        long sequence = lastRequest == null ? 1 : lastRequest.id + 1;
        lastRequest = new Snapshot(generation, sequence, now, placed, yaw.positive, yaw.negative,
                pitch.positive, pitch.negative, reversed, tracked);
        pending.put(id, lastRequest);
        finishInterval();
        return lastRequest;
    }

    void onPlaceConfirmed(ScaffoldPlacement placement) {
        if (reloadPending || !isTracking() || placement == null) {
            reset();
            return;
        }
        Snapshot sample = pending.remove(placement.id());
        if (sample == null || sample.generation != generation || sample.id <= confirmedId) return;
        long previous = confirmedId;
        confirmedId = sample.id;
        // The first confirmation after a gap anchors the next interval.
        if (previous == 0 || sample.id != previous + 1) {
            clearEvidence();
            return;
        }
        samples.addLast(sample);
        if (samples.size() < WINDOW) return;
        if (distance(samples.getFirst().placed, sample.placed) < WINDOW / 2) {
            clearEvidence();
            return;
        }
        Window window = new Window();
        for (Snapshot interval : samples) window.add(interval);
        for (int i = 0; i < STRIDE; i++) samples.removeFirst();
        evaluate(window);
    }

    private void evaluate(Window window) {
        double yawTotal = window.yawPositive + window.yawNegative;
        double pitchTotal = window.pitchPositive + window.pitchNegative;
        double total = yawTotal + pitchTotal;
        double jitter = 2 * (Math.min(window.yawPositive, window.yawNegative)
                + Math.min(window.pitchPositive, window.pitchNegative));
        double ratio = total == 0 ? 0 : jitter / total;
        boolean random = window.reversals >= 3 && total >= 24 && jitter >= 14 && ratio >= 0.55;
        boolean tracking = window.corrections >= 4 && total >= 16 && jitter >= 9 && ratio >= 0.45;
        boolean sustained = window.active >= 6 && window.substantial >= 4 && confirmedId - window.lastTurn < STRIDE;
        buffer = sustained && (random || tracking) ? buffer + 1 : Math.max(0, buffer - 0.75);
        if (buffer < 3) return;
        buffer = 1;
        String verbose = String.format(Locale.ROOT,
                "type=%s, active=%d, substantial=%d, reversed=%d, tracked=%d, "
                        + "yaw=%.2f, pitch=%.2f, jitter=%.2f, ratio=%.2f",
                tracking ? "Tracking" : "Random", window.active, window.substantial,
                window.reversals, window.corrections, yawTotal, pitchTotal, jitter, ratio);
        if (flagAndAlert(verbose) && shouldCancel()) {
            cancel();
            player.mitigateDamage();
        }
    }

    void reset() {
        reloadPending = false;
        pending.clear();
        if (lastRequest == null) return;
        generation++;
        lastRequest = null;
        confirmedId = 0;
        finishInterval();
        yaw.endRun();
        pitch.endRun();
        clearEvidence();
    }

    private void clearEvidence() {
        samples.clear();
        buffer = 0;
    }

    private static int distance(Vector3i a, Vector3i b) {
        return Math.abs(a.x - b.x) + Math.abs(a.z - b.z);
    }

    record Snapshot(long generation, long id, long nanos, Vector3i placed, double yawPositive, double yawNegative,
                    double pitchPositive, double pitchNegative, boolean reversed, boolean tracked) {
        boolean connects(Vector3i next, long now) {
            long gap = now - nanos;
            return gap > 0 && gap <= MAX_GAP && placed.y == next.y && distance(placed, next) == 1;
        }
    }

    private static final class Window {
        int active, substantial, reversals, corrections;
        long lastTurn;
        double yawPositive, yawNegative, pitchPositive, pitchNegative;

        void add(Snapshot sample) {
            double yaw = sample.yawPositive + sample.yawNegative;
            double pitch = sample.pitchPositive + sample.pitchNegative;
            if (yaw < 1.0 && pitch < 0.7) return;
            active++;
            if (yaw + pitch >= 2.0) {
                substantial++;
                lastTurn = sample.id;
            }
            if (sample.reversed) reversals++;
            if (sample.tracked) corrections++;
            double scale = Math.min(1.0, 12.0 / (yaw + pitch));
            yawPositive += sample.yawPositive * scale;
            yawNegative += sample.yawNegative * scale;
            pitchPositive += sample.pitchPositive * scale;
            pitchNegative += sample.pitchNegative * scale;
        }
    }

    private static final class Axis {
        double positive, negative, run;
        int steps;
        boolean canReverse, canTrack;

        void endRun() {
            run = 0;
            steps = 0;
            canReverse = canTrack = false;
        }
    }
}
