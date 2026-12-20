package cc.watchneko.checks.impl.scaffolding;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.impl.scaffolding.ScaffoldProcessor.Placement;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.math.MathUtil;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

@CheckData(name = "ScaffoldG", description = "Repeated aim corrections during same-Y bridging", setback = -1)
public final class ScaffoldG extends ScaffoldCheck {
    private static final long MAX_GAP = TimeUnit.SECONDS.toNanos(1);
    private static final int WINDOW = 8;
    private static final int STRIDE = 2;
    private final Axis yaw = new Axis();
    private final Axis pitch = new Axis();
    private final ArrayDeque<Snapshot> samples = new ArrayDeque<>(WINDOW);
    private Vector3i lastRequested;
    private long lastRequestTime;
    private long generation;
    private long requestId;
    private long confirmedId;
    private int untilEvaluation = 1;
    private volatile boolean reloadPending;

    public ScaffoldG(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        super.onReload(config);
        // Reload may run off the packet thread, including during construction.
        reloadPending = true;
    }

    boolean isTracking() {
        return isDetectionEnabled();
    }

    boolean isBridgePlacement(BlockPlace place, Vector3i placed) {
        if (!isTracking() || place.isCancelled() || !place.isBlock || place.replaceClicked
                || place.getFace() == BlockFace.OTHER || place.position.y != placed.y || !place.material.isSolid()) {
            return false;
        }
        // A jump changes the player's height, not the bridge level. Test horizontal reach independently.
        double height = player.y - placed.y;
        double dx = player.x - (placed.x + 0.5);
        double dz = player.z - (placed.z + 0.5);
        return height >= 1.0 && height <= 2.6 && dx * dx + dz * dz <= 4.0;
    }

    @Override
    public void process(RotationUpdate update) {
        if (lastRequested == null) return;
        if (reloadPending || !isTracking() || player.ignoreNextRotation || player.packetStateData.lastPacketWasTeleport
                || player.packetStateData.horseInteractCausedForcedRotation) {
            reset();
            return;
        }
        if (player.packetStateData.lastPacketWasOnePointSeventeenDuplicate) return;
        float dy = MathUtil.getAngleDifference(update.getTo().getYaw(), update.getFrom().getYaw());
        float from = update.getFrom().getPitch();
        float to = update.getTo().getPitch();
        float dp = to - from;
        if (!Float.isFinite(dy) || !Float.isFinite(dp) || Math.abs(dp) >= 35) {
            reset();
            return;
        }
        if (Math.abs(dy) >= 60) {
            // A target passing directly under the eye can flip yaw by 180 degrees.
            // Keep the measurable pitch movement, never score the yaw discontinuity itself.
            if (!nearVerticalTurn(from, to, dy)) {
                reset();
                return;
            }
            yaw.endRun();
        } else {
            yaw.add(dy);
        }
        pitch.add(dp);
    }

    private static boolean nearVerticalTurn(float from, float to, float deltaYaw) {
        if (Math.max(from, to) < 78 || Math.max(from, to) > 90) return false;
        double a = Math.toRadians(from);
        double b = Math.toRadians(to);
        double dot = Math.sin(a) * Math.sin(b) + Math.cos(a) * Math.cos(b) * Math.cos(Math.toRadians(deltaYaw));
        return dot > Math.cos(Math.toRadians(35));
    }

    void expire(long now) {
        if (lastRequested != null && now - lastRequestTime > MAX_GAP) reset();
    }

    Snapshot onRequest(Vector3i placed, long now, boolean eligible) {
        if (reloadPending) reset();
        if (!eligible) {
            reset();
            return null;
        }
        long gap = now - lastRequestTime;
        if (lastRequested != null && (gap <= 0 || gap > MAX_GAP || lastRequested.y != placed.y
                || Math.abs(lastRequested.x - placed.x) + Math.abs(lastRequested.z - placed.z) != 1)) {
            reset();
        }
        lastRequested = placed;
        lastRequestTime = now;
        // Freeze this interval before the next look packet. Even a stationary interval takes one slot.
        Snapshot sample = new Snapshot(generation, ++requestId, placed, yaw.positive, yaw.negative,
                pitch.positive, pitch.negative, yaw.reversed || pitch.reversed, yaw.tracked || pitch.tracked);
        yaw.finishInterval();
        pitch.finishInterval();
        return sample;
    }

    void onPlaceConfirmed(Placement placement) {
        if (reloadPending || !isTracking() || placement == null) {
            reset();
            return;
        }
        Snapshot sample = placement.rotation();
        if (sample == null || sample.generation != generation || sample.id <= confirmedId) return;
        // A missing/late request may have split the rotation interval. Use the next confirmation as a new anchor.
        boolean consecutive = confirmedId != 0 && sample.id == confirmedId + 1;
        confirmedId = sample.id;
        if (!consecutive) {
            clearEvidence();
            return;
        }
        if (samples.size() == WINDOW) samples.removeFirst();
        samples.addLast(sample);
        if (samples.size() == WINDOW && --untilEvaluation <= 0) {
            untilEvaluation = STRIDE;
            analyze();
        }
    }

    private void analyze() {
        // Adjacent placements alone also describe rebuilding the same few blocks.
        Vector3i first = samples.getFirst().placed;
        Vector3i last = samples.getLast().placed;
        if (Math.abs(first.x - last.x) + Math.abs(first.z - last.z) < WINDOW / 2) {
            clearEvidence();
            return;
        }
        int active = 0, substantial = 0, reversed = 0, tracked = 0, index = 0;
        boolean fresh = false;
        double yawPositive = 0, yawNegative = 0, pitchPositive = 0, pitchNegative = 0;
        for (Snapshot sample : samples) {
            index++;
            double y = sample.yawPositive + sample.yawNegative;
            double p = sample.pitchPositive + sample.pitchNegative;
            if (y < 1.0 && p < 0.7) continue;
            active++;
            if (y + p >= 2.0) {
                substantial++;
                if (index > WINDOW - STRIDE) fresh = true;
            }
            if (sample.reversed) reversed++;
            if (sample.tracked) tracked++;
            // Limit the influence of a single flick, preserving the ratio of both directions.
            double scale = Math.min(1.0, 12.0 / (y + p));
            yawPositive += sample.yawPositive * scale;
            yawNegative += sample.yawNegative * scale;
            pitchPositive += sample.pitchPositive * scale;
            pitchNegative += sample.pitchNegative * scale;
        }
        double totalYaw = yawPositive + yawNegative;
        double totalPitch = pitchPositive + pitchNegative;
        double total = totalYaw + totalPitch;
        // Path length minus net displacement, including reversals across placement boundaries.
        double jitter = 2 * (Math.min(yawPositive, yawNegative) + Math.min(pitchPositive, pitchNegative));
        double ratio = total == 0 ? 0 : jitter / total;
        boolean random = reversed >= 3 && total >= 24 && jitter >= 14 && ratio >= 0.55;
        boolean tracking = tracked >= 4 && total >= 16 && jitter >= 9 && ratio >= 0.45;
        if (!fresh || active < 6 || substantial < 4 || (!random && !tracking)) {
            buffer = Math.max(0, buffer - 0.75);
        } else if (++buffer >= 3) {
            buffer = 1;
            flagAndAlert(String.format(Locale.ROOT,
                    "type=%s, active=%d, substantial=%d, reversed=%d, tracked=%d, yaw=%.2f, pitch=%.2f, jitter=%.2f, ratio=%.2f",
                    tracking ? "Tracking" : "Random", active, substantial, reversed, tracked, totalYaw, totalPitch, jitter, ratio));
        }
    }

    void reset() {
        reloadPending = false;
        if (lastRequested == null) return;
        generation++;
        lastRequested = null;
        confirmedId = requestId = 0;
        yaw.reset();
        pitch.reset();
        clearEvidence();
    }

    private void clearEvidence() {
        samples.clear();
        untilEvaluation = 1;
        buffer = 0;
    }

    record Snapshot(long generation, long id, Vector3i placed, double yawPositive, double yawNegative,
                    double pitchPositive, double pitchNegative, boolean reversed, boolean tracked) {}

    private static final class Axis {
        private double positive, negative;
        private boolean reversed, tracked;
        private double run;
        private int steps;
        private boolean canReverse, canTrack;

        void add(float delta) {
            float distance = Math.abs(delta);
            if (distance < 0.15F) return;
            if (delta > 0) positive += distance;
            else negative += distance;
            if (run * delta < 0) {
                canReverse = Math.abs(run) >= 0.8;
                canTrack = steps >= 2 && Math.abs(run) >= 1.2;
                run = 0;
                steps = 0;
            }
            run += delta;
            steps++;
            // A smooth correction can take several packets. Count each threshold crossing only once.
            if (canReverse && Math.abs(run) >= 0.5) {
                reversed = true;
                canReverse = false;
            }
            if (canTrack && Math.abs(run) >= 1.0) {
                tracked = true;
                canTrack = false;
            }
        }

        void finishInterval() {
            // Keep the direction: the correction often arrives just after the placement.
            positive = negative = 0;
            reversed = tracked = false;
        }

        void reset() {
            finishInterval();
            endRun();
        }

        void endRun() {
            run = 0;
            steps = 0;
            canReverse = canTrack = false;
        }
    }
}
