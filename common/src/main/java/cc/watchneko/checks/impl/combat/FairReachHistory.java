package cc.watchneko.checks.impl.combat;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/** Outbound target positions for the capped PvP view, confined to the observer's packet thread. */
final class FairReachHistory {
    private static final int MAX_SAMPLES = 128;
    private static final long INTERPOLATION_NANOS = TimeUnit.MILLISECONDS.toNanos(3 * 65);
    private static final long MIN_RETENTION_NANOS = TimeUnit.SECONDS.toNanos(2) + INTERPOLATION_NANOS;

    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private final long settleAfterNanos;

    FairReachHistory(int maxCompensationMillis) {
        // A remote player's position interpolates over three client ticks. Allow jitter on each tick.
        settleAfterNanos = TimeUnit.MILLISECONDS.toNanos(maxCompensationMillis) + INTERPOLATION_NANOS;
    }

    void record(long sentAt, int receipt, double x, double y, double z) {
        samples.addLast(new Sample(sentAt, receipt, x, y, z));
        long retention = Math.max(MIN_RETENTION_NANOS, settleAfterNanos);
        while (samples.size() > MAX_SAMPLES || sentAt - samples.getFirst().sentAt() > retention) {
            samples.removeFirst();
        }
    }

    Bounds cappedBounds(long now, int lastReceipt) {
        return settledBounds(now, lastReceipt, settleAfterNanos);
    }

    Bounds cappedBounds(long now, int lastReceipt, int compensationMillis) {
        return settledBounds(now, lastReceipt, TimeUnit.MILLISECONDS.toNanos(compensationMillis) + INTERPOLATION_NANOS);
    }

    private Bounds settledBounds(long now, int lastReceipt, long settleNanos) {
        Sample anchor = null;
        for (Sample sample : samples) {
            if (now - sample.sentAt() < settleNanos) break;
            anchor = sample;
        }
        if (anchor == null || anchor.receipt() <= lastReceipt) {
            return null;
        }

        // Include newer destinations and the space between them, so a target coming back into range is allowed.
        double minX = anchor.x(), maxX = anchor.x();
        double minY = anchor.y(), maxY = anchor.y();
        double minZ = anchor.z(), maxZ = anchor.z();
        for (Sample sample : samples) {
            if (sample.sentAt() - anchor.sentAt() < 0) continue;
            minX = Math.min(minX, sample.x());
            minY = Math.min(minY, sample.y());
            minZ = Math.min(minZ, sample.z());
            maxX = Math.max(maxX, sample.x());
            maxY = Math.max(maxY, sample.y());
            maxZ = Math.max(maxZ, sample.z());
        }
        return new Bounds(minX, minY, minZ, maxX, maxY, maxZ);
    }

    void clear() {
        samples.clear();
    }

    record Bounds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {}

    private record Sample(long sentAt, int receipt, double x, double y, double z) {}
}
