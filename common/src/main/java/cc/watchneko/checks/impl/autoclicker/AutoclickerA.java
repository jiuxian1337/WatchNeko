package cc.watchneko.checks.impl.autoclicker;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.math.Statistics;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@CheckData(name = "AutoclickerA", description = "Stable and repeated combat swing timing")
public final class AutoclickerA extends Check implements PacketCheck {
    private Settings settings;
    private Timing timing;
    private long lastMove;
    private long lastAttack;
    private boolean collectClicks;

    public AutoclickerA(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        int stack = GrimMath.clamp(config.getIntElse("AutoclickerA.stack-size", 100), 20, 300);
        int window = GrimMath.clamp(config.getIntElse("AutoclickerA.window-size", 20), 5, 60);
        double maxGap = 50.0 * GrimMath.clamp(config.getIntElse("AutoclickerA.max-delay-ticks", 25), 3, 60);
        settings = new Settings(config.getBooleanElse("AutoclickerA.enabled", true),
                TimeUnit.MILLISECONDS.toNanos(Math.max(0L, Math.min(5000L, config.getLongElse("AutoclickerA.require-move-within-ms", 500)))),
                TimeUnit.MILLISECONDS.toNanos(Math.max(250L, Math.min(15000L, config.getLongElse("AutoclickerA.require-attack-within-ms", 7000)))));
        timing = new Timing(window, Math.max(3, (stack + window - 1) / window), maxGap,
                config.getDoubleElse("AutoclickerA.entropy-jiff-min", 0.04),
                config.getDoubleElse("AutoclickerA.entropy-jiff-max", 0.06));
        collectClicks = false;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || !settings.enabled() || event.isCancelled()) return;

        long now = System.nanoTime();
        if (isTickPacketIncludingNonMovement(event.getPacketType()) || event.getPacketType() == PacketType.Play.Client.VEHICLE_MOVE) {
            lastMove = now;
        }
        if (System.currentTimeMillis() - player.lastServerTeleport < 500) {
            collectClicks = false;
            timing.reset();
            return;
        }
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            DiggingAction action = new WrapperPlayClientPlayerDigging(event).getAction();
            if (action == DiggingAction.START_DIGGING || action == DiggingAction.FINISHED_DIGGING || action == DiggingAction.CANCELLED_DIGGING) {
                collectClicks = false;
                timing.reset();
            }
            return;
        }
        int targetId = CombatPackets.attackTarget(event);
        if (targetId >= 0) {
            var target = player.compensatedEntities.getEntity(targetId);
            if (target != null && !target.isDead && target.canHit()) {
                lastAttack = now;
                collectClicks = true;
            }
            return;
        }
        if (!CombatPackets.isMainHandSwing(event)) return;
        if (!collectClicks || now - lastAttack >= settings.attackAge()
                || (settings.moveAge() > 0 && now - lastMove >= settings.moveAge())
                || !player.isTickingReliablyFor(3) || player.inVehicle()) {
            timing.reset();
            return;
        }
        String reason = timing.add(now);
        if (reason != null && flagAndAlert(reason)) player.mitigateDamage();
    }

    private record Settings(boolean enabled, long moveAge, long attackAge) {}

    static final class Timing {
        private final ClickIntervals intervals;
        private final int entropyWindows;
        private final double entropyMin;
        private final double entropyMax;
        private final List<Double> entropies = new ArrayList<>();
        private double[] previous;
        private int stableWindows;
        private int repeats;

        Timing(int window, int entropyWindows, double maxGap, double entropyMin, double entropyMax) {
            intervals = new ClickIntervals(window, 8, maxGap);
            this.entropyWindows = entropyWindows;
            this.entropyMin = entropyMin;
            this.entropyMax = entropyMax;
        }

        String add(long now) {
            if (intervals.add(now) == 0) clearEvidence();
            double[] current = intervals.completedWindow();
            if (current == null) return null;
            if (ClickIntervals.followsClientTicks(current)) {
                clearEvidence();
                return null;
            }

            List<Double> raw = new ArrayList<>(current.length);
            List<Long> ticks = new ArrayList<>(current.length);
            for (double gap : current) {
                raw.add(gap);
                ticks.add((long) (gap / 50));
            }
            double mean = Statistics.getAverage(raw);
            double deviation = Statistics.getStandardDeviation(raw);
            double kurtosis = Statistics.getKurtosis(raw);
            if (mean <= 125 && (deviation <= 2 || deviation <= 4 && kurtosis < -0.75)) {
                stableWindows++;
            } else {
                stableWindows = 0;
            }
            if (stableWindows >= 2) {
                clearEvidence();
                return "stable click intervals, deviation=" + deviation + "ms kurtosis=" + kurtosis;
            }

            if (previous != null && repeatsInOrder(previous, current, Math.max(1.5, mean * 0.025))) {
                repeats++;
            } else {
                repeats = 0;
            }
            previous = current.clone();
            entropies.add(Statistics.getShannonEntropy(ticks));
            if (entropies.size() > entropyWindows) entropies.remove(0);
            if (repeats >= 2 && entropies.size() == entropyWindows) {
                var jiff = Statistics.getJiffDelta(entropies, 2);
                if (Statistics.getMin(jiff) < entropyMin && Statistics.getMax(jiff) < entropyMax) {
                    clearEvidence();
                    return "repeating ordered click intervals";
                }
            }
            return null;
        }

        private static boolean repeatsInOrder(double[] previous, double[] current, double tolerance) {
            double error = 0;
            for (int index = 0; index < current.length; index++) {
                double difference = Math.abs(previous[index] - current[index]);
                if (difference > 3 * tolerance) return false;
                error += difference;
            }
            return error <= current.length * tolerance;
        }

        void reset() {
            intervals.reset();
            clearEvidence();
        }

        private void clearEvidence() {
            previous = null;
            entropies.clear();
            stableWindows = 0;
            repeats = 0;
        }
    }
}
