package cc.watchneko.checks.impl.aim;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.math.MathUtil;
import com.github.retrooper.packetevents.protocol.player.GameMode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

// Original author: Dg32z
// https://github.com/Dg32z
@CheckData(name = "AimD", configName = "AimD", decay = 0.85, experimental = true,
        requiresExactPunishmentMatch = true)
public final class AimD extends Check implements RotationCheck {
    private static final int WINDOW_SIZE = 60;
    private static final int SHAPE_HISTORY = 10;
    private static final int ENTROPY_HISTORY = 7;

    private final List<Float> yaws = new ArrayList<>(WINDOW_SIZE);
    private final List<Float> pitches = new ArrayList<>(WINDOW_SIZE);
    private final ArrayDeque<Integer> distinctYawHistory = new ArrayDeque<>(SHAPE_HISTORY);
    private final ArrayDeque<Double> kurtosisHistory = new ArrayDeque<>(SHAPE_HISTORY);
    private final ArrayDeque<Double> correctedKurtosisHistory = new ArrayDeque<>(SHAPE_HISTORY);
    private final ArrayDeque<Double> yawEntropyHistory = new ArrayDeque<>(ENTROPY_HISTORY);
    private final ArrayDeque<Double> pitchEntropyHistory = new ArrayDeque<>(ENTROPY_HISTORY);
    private UUID world;
    private long lastTeleport;
    private int completedWindows;
    private double shapeBuffer;
    private double kurtosisBuffer;
    private double variationBuffer;
    private double consistencyBuffer;
    private double entropyBuffer;

    public AimD(PlayerData player) {
        super(player);
    }

    @Override
    public void process(RotationUpdate update) {
        UUID currentWorld = player.getWorldUID();
        if (currentWorld == null || !currentWorld.equals(world) || lastTeleport != player.lastServerTeleport) {
            resetEvidence();
            world = currentWorld;
            lastTeleport = player.lastServerTeleport;
        }
        if (currentWorld == null || !isDetectionEnabled()
                || player.gamemode != GameMode.SURVIVAL && player.gamemode != GameMode.ADVENTURE
                || !player.actionManager.hasAttackedSince(1400L) || player.inVehicle() || player.isGliding || player.isFlying
                || player.vehicleData.wasVehicleSwitch || player.packetStateData.lastPacketWasTeleport
                || player.packetStateData.horseInteractCausedForcedRotation || update.isCinematic() || update.isCinematic2()
                || !player.isTickingReliablyFor(3)) {
            resetEvidence();
            return;
        }
        if (player.packetStateData.lastPacketWasOnePointSeventeenDuplicate || Math.abs(update.getTo().getPitch()) >= 89.9f) return;

        double sensitivity = player.calculateSensitivity();
        if (!(sensitivity >= 40)) {
            resetEvidence();
            return;
        }

        float yaw = MathUtil.getAngleDifference(update.getTo().getYaw(), update.getFrom().getYaw());
        float pitch = update.getTo().getPitch() - update.getFrom().getPitch();
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch)
                || Math.abs(yaw) < 0.35f && Math.abs(pitch) < 0.2f) return;
        yaws.add(yaw);
        pitches.add(pitch);
        if (yaws.size() < WINDOW_SIZE) return;

        analyze(sensitivity);
        completedWindows++;
        yaws.clear();
        pitches.clear();
    }

    private void analyze(double sensitivity) {
        List<Float> yawMagnitudes = yaws.stream().map(Math::abs).toList();
        List<Float> pitchMagnitudes = pitches.stream().map(Math::abs).toList();
        double avgYaw = MathUtil.getAverage(yawMagnitudes);
        double avgPitch = MathUtil.getAverage(pitchMagnitudes);

        int distinctYaw = distinct(yaws);
        double yawKurtosis = excessKurtosis(yaws);
        int spikes = countOutliers(yawMagnitudes) + countOutliers(pitchMagnitudes);
        double correlation = pearson(yawMagnitudes, pitchMagnitudes);
        String shape = suspiciousShape(distinctYaw, yawKurtosis, correlation, spikes, avgYaw, avgPitch,
                MathUtil.getMax(yawMagnitudes), MathUtil.getMax(pitchMagnitudes));
        remember(distinctYawHistory, distinctYaw, SHAPE_HISTORY);
        remember(kurtosisHistory, yawKurtosis, SHAPE_HISTORY);

        if (shape != null) {
            shapeBuffer += completedWindows < 3 ? 0.3 : 0.5;
            if (shapeBuffer >= (completedWindows < 3 ? 1.7 : 1.5)
                    && flagAndAlert(String.format(Locale.ROOT, "%s dy=%d, kurtosis=%.2f, correlation=%.3f, spikes=%d",
                            shape, distinctYaw, yawKurtosis, correlation, spikes))) {
                shapeBuffer = 0;
            }
        } else {
            shapeBuffer *= 0.2;
        }

        double variation = variation(yaws, pitches);
        variationBuffer = variation < 0.08 && avgYaw > 1 ? variationBuffer + 1 : variationBuffer * 0.85;
        if (variationBuffer > 4 && flagAndAlert(String.format(Locale.ROOT, "variation=%.4f", variation))) {
            variationBuffer *= 0.75;
        }

        double consistency = consistency(yaws, pitches);
        consistencyBuffer = consistency > 0.85 ? consistencyBuffer + 1 : consistencyBuffer * 0.95;
        if (consistencyBuffer > 4 && flagAndAlert(String.format(Locale.ROOT, "consistency=%.3f", consistency))) {
            consistencyBuffer *= 0.75;
        }

        if (sensitivity > 48) {
            checkEntropy(avgYaw, avgPitch);
            checkKurtosis(yawKurtosis, avgYaw);
        } else {
            yawEntropyHistory.clear();
            pitchEntropyHistory.clear();
            correctedKurtosisHistory.clear();
            entropyBuffer = 0;
            kurtosisBuffer = 0;
        }
    }

    private String suspiciousShape(int distinctYaw, double yawKurtosis, double correlation, int spikes,
                                   double avgYaw, double avgPitch, double maxYaw, double maxPitch) {
        Integer previous = distinctYawHistory.peekLast();
        if (distinctYaw > 30 && distinctYaw < 80 && Math.abs(yawKurtosis) < 3 && correlation > 0.1 && correlation < 0.7
                || yawKurtosis > 15 && distinctYaw > 20 && spikes < 15
                    && kurtosisHistory.stream().noneMatch(value -> value > 10)
                || previous != null && distinctYaw > 15 && yawKurtosis < 5 && hasNormalGrowth(distinctYaw, previous)) {
            return null;
        }
        if (distinctYaw < 20 && yawKurtosis > 15 && correlation < 0.5 && avgYaw > 0.5 && completedWindows > 1) {
            return "shape-1";
        }
        if (yawKurtosis > 4 && yawKurtosis < 15 && spikes > 16 && correlation < 0.3
                && maxYaw < 30 && avgYaw > 0.5 && avgPitch > 0.5 && maxPitch < 5) {
            return "shape-2";
        }
        if (yawKurtosis > 20 && spikes > 90 && correlation < 0.475
                && kurtosisHistory.stream().filter(value -> value > 15).count() > 2) {
            return "shape-3";
        }
        return null;
    }

    static boolean hasNormalGrowth(int current, int previous) {
        if (previous <= 0) return false;
        double growth = (double) current / previous;
        return growth > 1.2 && growth < 2.5;
    }

    private void checkEntropy(double avgYaw, double avgPitch) {
        double yawEntropy = MathUtil.calculateNEntropy(yaws);
        double pitchEntropy = MathUtil.calculateNEntropy(pitches);
        if (yawEntropyHistory.size() == ENTROPY_HISTORY) {
            double entropyGap = Math.abs(yawEntropy - pitchEntropy);
            boolean nonzeroEntropy = yawEntropy >= 0.01 && pitchEntropy >= 0.01;
            boolean bothMoving = avgYaw > 2 && avgPitch > 2;
            boolean suspicious = entropyGap > 3
                    || entropyGap > 0 && entropyGap < 0.01 && avgYaw > 1 && avgPitch > 1
                    || nonzeroEntropy && bothMoving && (yawEntropy < 1 && pitchEntropy > 2 || pitchEntropy < 1 && yawEntropy > 2)
                    || nonzeroEntropy && bothMoving && yawEntropy < 0.5 && pitchEntropy < 0.5
                        && meanAbsoluteDifference(yawEntropyHistory, yawEntropy) < 0.1
                        && meanAbsoluteDifference(pitchEntropyHistory, pitchEntropy) < 0.1;
            entropyBuffer = suspicious ? entropyBuffer + 1 : entropyBuffer * 0.85;
            if (entropyBuffer > 3 && flagAndAlert(String.format(Locale.ROOT, "yaw entropy=%.3f, pitch entropy=%.3f",
                    yawEntropy, pitchEntropy))) {
                entropyBuffer *= 0.95;
            }
        }
        remember(yawEntropyHistory, yawEntropy, ENTROPY_HISTORY);
        remember(pitchEntropyHistory, pitchEntropy, ENTROPY_HISTORY);
    }

    private void checkKurtosis(double kurtosis, double avgYaw) {
        double n = yaws.size();
        double corrected = correctedExcessKurtosis(kurtosis, n);
        long similar = correctedKurtosisHistory.stream().filter(value -> Math.abs(value - corrected) < 2).count();
        if (Math.abs(corrected) > 15 + 10 * Math.log10(n) && similar > 2 && avgYaw > 5) {
            kurtosisBuffer += 2;
            if (kurtosisBuffer > 8 && flagAndAlert(String.format(Locale.ROOT, "excess kurtosis=%.2f", corrected))) {
                kurtosisBuffer = 0;
            }
        } else {
            kurtosisBuffer *= 0.85;
        }
        remember(correctedKurtosisHistory, corrected, SHAPE_HISTORY);
    }

    private void resetEvidence() {
        yaws.clear();
        pitches.clear();
        distinctYawHistory.clear();
        kurtosisHistory.clear();
        correctedKurtosisHistory.clear();
        yawEntropyHistory.clear();
        pitchEntropyHistory.clear();
        completedWindows = 0;
        shapeBuffer = kurtosisBuffer = variationBuffer = consistencyBuffer = entropyBuffer = 0;
    }

    private static <T> void remember(ArrayDeque<T> history, T value, int capacity) {
        if (history.size() == capacity) history.removeFirst();
        history.addLast(value);
    }

    private static double meanAbsoluteDifference(ArrayDeque<Double> history, double current) {
        return history.stream().mapToDouble(value -> Math.abs(value - current)).average().orElse(0);
    }

    private static int distinct(List<Float> samples) {
        Set<Long> distinct = new HashSet<>();
        for (float sample : samples) distinct.add(Math.round(sample * 100.0));
        return distinct.size();
    }

    private static double variation(List<Float> x, List<Float> y) {
        double sum = 0;
        double squares = 0;
        for (int index = 0; index < x.size(); index++) {
            double first = x.get(index);
            double second = y.get(index);
            sum += first + second;
            squares += first * first + second * second;
        }
        int count = 2 * x.size();
        double mean = sum / count;
        return Math.sqrt(Math.max(0, squares / count - mean * mean));
    }

    private static double consistency(List<Float> x, List<Float> y) {
        Map<Integer, Integer> occurrences = new HashMap<>();
        int total = 0;
        int highest = 0;
        for (List<Float> axis : List.of(x, y)) {
            for (int index = 1; index < axis.size(); index++) {
                int change = Math.round((axis.get(index) - axis.get(index - 1)) * 10);
                if (change != 0) {
                    total++;
                    highest = Math.max(highest, occurrences.merge(change, 1, Integer::sum));
                }
            }
        }
        return total == 0 ? 0 : (double) highest / total;
    }

    static int countOutliers(List<Float> samples) {
        double mean = MathUtil.getAverage(samples);
        double deviation = standardDeviation(samples, mean);
        if (deviation == 0) return 0;
        int count = 0;
        for (float sample : samples) {
            if (Math.abs(sample - mean) > deviation) count++;
        }
        return count;
    }

    private static double excessKurtosis(List<Float> samples) {
        double mean = MathUtil.getAverage(samples);
        double deviation = standardDeviation(samples, mean);
        if (deviation == 0) return 0;
        double sum = 0;
        for (float sample : samples) {
            double normalized = (sample - mean) / deviation;
            double square = normalized * normalized;
            sum += square * square;
        }
        return sum / samples.size() - 3;
    }

    static double correctedExcessKurtosis(double kurtosis, double n) {
        return (n - 1) * ((n + 1) * kurtosis + 6) / ((n - 2) * (n - 3));
    }

    static double pearson(List<Float> x, List<Float> y) {
        double meanX = MathUtil.getAverage(x);
        double meanY = MathUtil.getAverage(y);
        double covariance = 0;
        double varianceX = 0;
        double varianceY = 0;
        for (int index = 0; index < x.size(); index++) {
            double dx = x.get(index) - meanX;
            double dy = y.get(index) - meanY;
            covariance += dx * dy;
            varianceX += dx * dx;
            varianceY += dy * dy;
        }
        return varianceX == 0 || varianceY == 0 ? 0 : covariance / Math.sqrt(varianceX * varianceY);
    }

    private static double standardDeviation(List<Float> samples, double mean) {
        double squared = 0;
        for (float sample : samples) {
            double difference = sample - mean;
            squared += difference * difference;
        }
        return Math.sqrt(squared / samples.size());
    }
}
