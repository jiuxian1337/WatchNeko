package cc.watchneko.checks.impl.autoclicker;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.player.GameMode;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

@CheckData(name = "AutoclickerB", alternativeName = "AutoclickerF", description = "Repeated ordered combat attack intervals",
        setback = -1)
public final class AutoclickerB extends Check implements PacketCheck {
    private static final long TELEPORT_GRACE_MS = 500;
    private static final long MIN_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    private volatile int windowSize = 24;
    private volatile int requiredMatches = 2;
    private volatile long maxGapNanos = TimeUnit.MILLISECONDS.toNanos(350);
    private volatile long combatWindowNanos = TimeUnit.MILLISECONDS.toNanos(3000);
    private volatile double minCorrelation = 0.95;
    private volatile double maxRelativeError = 0.10;
    private volatile double minDeviationNanos = 4_000_000;
    private double[] first;
    private double[] second;
    private int samples;
    private int consecutiveMatches;
    private boolean anchored;
    private long previousTime;
    private boolean inCombat;
    private long lastAttack;
    private long teleportTime;

    public AutoclickerB(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        double correlation = config.getDoubleElse("AutoclickerB.min-correlation", 0.95);
        double relativeError = config.getDoubleElse("AutoclickerB.max-relative-error", 0.10);
        double minimumDeviation = config.getDoubleElse("AutoclickerB.min-deviation-ms", 4.0);
        windowSize = Math.max(16, Math.min(96, config.getIntElse("AutoclickerB.window-size", 24)));
        requiredMatches = Math.max(1, Math.min(10, config.getIntElse("AutoclickerB.required-matches", 2)));
        maxGapNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(50, Math.min(1500, config.getIntElse("AutoclickerB.max-gap-ms", 350))));
        combatWindowNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(250, Math.min(10_000, config.getIntElse("AutoclickerB.combat-window-ms", 3000))));
        minCorrelation = correlation > 0 && correlation <= 1 ? correlation : 0.95;
        maxRelativeError = relativeError > 0 && relativeError < 1 ? relativeError : 0.10;
        minDeviationNanos = minimumDeviation > 0 && minimumDeviation <= 100 ? minimumDeviation * 1_000_000 : 4_000_000;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled()
                || player.inVehicle() || player.gamemode == GameMode.SPECTATOR || player.gamemode == GameMode.CREATIVE) {
            endCombat();
            return;
        }
        int size = windowSize;
        if (first == null || first.length != size) {
            endCombat();
            first = new double[size];
            second = new double[size];
        }
        if (teleportTime != player.lastServerTeleport) {
            teleportTime = player.lastServerTeleport;
            endCombat();
        }

        int targetId = CombatPackets.attackTarget(event);
        if (targetId < 0) return;
        if (event.isCancelled() || !player.isTickingReliablyFor(3)
                || System.currentTimeMillis() - teleportTime < TELEPORT_GRACE_MS) {
            endCombat();
            return;
        }

        PacketEntity target = player.compensatedEntities.getEntity(targetId);
        if (target == null || !target.canHit() || target.isDead) {
            endCombat();
            return;
        }

        long now = System.nanoTime();
        if (inCombat && now - lastAttack > combatWindowNanos) {
            endCombat();
        }
        inCombat = true;
        lastAttack = now;

        long interval = now - previousTime;
        previousTime = now;
        // Coalesced arrivals cannot establish the time between client swings.
        if (!anchored || interval < MIN_INTERVAL_NANOS || interval > maxGapNanos) {
            resetWindows();
            anchored = true;
            return;
        }
        if (samples < first.length) {
            first[samples] = interval;
        } else {
            second[samples - first.length] = interval;
        }
        if (++samples < first.length + second.length) return;

        samples = 0;
        String match = compare(first, second);
        if (match == null) {
            consecutiveMatches = 0;
            return;
        }
        if (++consecutiveMatches >= requiredMatches) {
            consecutiveMatches = 0;
            flagAndAlert(match);
        }
    }

    private void endCombat() {
        inCombat = false;
        resetWindows();
    }

    private void resetWindows() {
        samples = 0;
        consecutiveMatches = 0;
        anchored = false;
    }

    private String compare(double[] first, double[] second) {
        double firstSum = 0;
        double secondSum = 0;
        double absoluteError = 0;
        for (int i = 0; i < first.length; i++) {
            firstSum += first[i];
            secondSum += second[i];
            absoluteError += Math.abs(first[i] - second[i]);
        }
        double error = absoluteError / ((firstSum + secondSum) * 0.5);
        if (error > maxRelativeError) return null;

        double firstMean = firstSum / first.length;
        double secondMean = secondSum / second.length;
        double firstSquares = 0;
        double secondSquares = 0;
        double products = 0;
        for (int i = 0; i < first.length; i++) {
            double a = first[i] - firstMean;
            double b = second[i] - secondMean;
            firstSquares += a * a;
            secondSquares += b * b;
            products += a * b;
        }
        double deviationFloor = first.length * minDeviationNanos * minDeviationNanos;
        if (firstSquares < deviationFloor || secondSquares < deviationFloor) return null;
        double correlation = products / Math.sqrt(firstSquares * secondSquares);
        if (correlation < minCorrelation || followsShortPeriod(first, firstMean, firstSquares)
                || followsShortPeriod(second, secondMean, secondSquares)) return null;
        return String.format(Locale.ROOT, "corr=%.3f, error=%.3f, intervals=%d",
                Math.min(correlation, 1.0), error, first.length * 2);
    }

    private static boolean followsShortPeriod(double[] intervals, double mean, double totalSquares) {
        // A shared short cadence can make two windows look identical without a distinctive sequence.
        for (int period = 2; period <= Math.min(8, intervals.length / 3); period++) {
            double explained = 0;
            for (int phase = 0; phase < period; phase++) {
                double sum = 0;
                int count = 0;
                for (int i = phase; i < intervals.length; i += period) {
                    sum += intervals[i] - mean;
                    count++;
                }
                explained += sum * sum / count;
            }
            if (explained >= totalSquares * 0.8) return true;
        }
        return false;
    }
}
