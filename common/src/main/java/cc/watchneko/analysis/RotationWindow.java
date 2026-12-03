package cc.watchneko.analysis;

import java.util.Arrays;
import java.util.Optional;

/** A bounded stream of signed rotation updates around an attack. */
public final class RotationWindow {

    public static final int RADIUS = 5;
    public static final int WINDOW_SIZE = 2 * RADIUS + 1;
    public static final int FEATURE_DIMENSIONS = WINDOW_SIZE * 2;
    public static final int V2_FEATURE_DIMENSIONS = FEATURE_DIMENSIONS + 2 + WINDOW_SIZE - 1;

    private static final int CAPACITY = WINDOW_SIZE * 4;
    private static final double EPSILON = 1.0E-6;
    private static final int WAITING = -1;
    private static final int INVALID = -2;

    public enum State { READY, WAITING_FOR_ROTATIONS, INCOMPLETE }

    private record Frame(long sequence, long nanos, float deltaYaw, float deltaPitch) {}

    public record ExtractedWindow(double[] features, double energy) {}

    private final Frame[] frames = new Frame[CAPACITY];
    private int start;
    private int size;

    public void append(final long sequence, final float deltaYaw, final float deltaPitch) {
        append(sequence, System.nanoTime(), deltaYaw, deltaPitch);
    }

    public void append(final long sequence, final long nanos, final float deltaYaw, final float deltaPitch) {
        if (!Float.isFinite(deltaYaw) || !Float.isFinite(deltaPitch)) {
            return;
        }
        if (size > 0 && sequence <= at(size - 1).sequence()) {
            clear();
        }
        if (size == CAPACITY) {
            frames[start] = new Frame(sequence, nanos, deltaYaw, deltaPitch);
            start = (start + 1) % CAPACITY;
        } else {
            frames[(start + size++) % CAPACITY] = new Frame(sequence, nanos, deltaYaw, deltaPitch);
        }
    }

    public void clear() {
        Arrays.fill(frames, null);
        start = 0;
        size = 0;
    }

    public int size() {
        return size;
    }

    public long oldestSequence() {
        return size == 0 ? Long.MAX_VALUE : at(0).sequence();
    }

    public State state(final long sequence) {
        return switch (centerIndex(sequence)) {
            case WAITING -> State.WAITING_FOR_ROTATIONS;
            case INVALID -> State.INCOMPLETE;
            default -> State.READY;
        };
    }

    public Optional<ExtractedWindow> extract(final long centerSequence) {
        return extract(centerSequence, 1);
    }

    public Optional<ExtractedWindow> extract(final long centerSequence, final int featureVersion) {
        if (featureVersion != 1 && featureVersion != 2) {
            throw new IllegalArgumentException("Unsupported feature version " + featureVersion);
        }
        final int center = centerIndex(centerSequence);
        if (center < 0) {
            return Optional.empty();
        }

        final int first = center - RADIUS;
        final int last = center + RADIUS;
        double maxYaw = 0.0;
        double maxPitch = 0.0;
        double energy = 0.0;
        for (int i = first; i <= last; i++) {
            final double yaw = Math.abs(at(i).deltaYaw());
            final double pitch = Math.abs(at(i).deltaPitch());
            maxYaw = Math.max(maxYaw, yaw);
            maxPitch = Math.max(maxPitch, pitch);
            energy += yaw + pitch;
        }

        final double yawScale = Math.max(maxYaw, EPSILON);
        final double pitchScale = Math.max(maxPitch, EPSILON);
        final boolean timed = featureVersion == 2;
        final double[] features = new double[timed ? V2_FEATURE_DIMENSIONS : FEATURE_DIMENSIONS];
        int output = 0;
        for (int i = first; i <= last; i++) {
            features[output++] = at(i).deltaYaw() / yawScale;
            features[output++] = at(i).deltaPitch() / pitchScale;
        }
        if (timed) {
            features[output++] = maxYaw;
            features[output++] = maxPitch;
            for (int i = first + 1; i <= last; i++) {
                features[output++] = Math.max(0L, at(i).nanos() - at(i - 1).nanos()) / 1_000_000.0;
            }
        }
        return Optional.of(new ExtractedWindow(features, energy));
    }

    private int centerIndex(final long sequence) {
        if (size == 0 || at(size - 1).sequence() < sequence) {
            return WAITING;
        }
        int low = 0;
        int high = size - 1;
        while (low < high) {
            final int mid = (low + high) >>> 1;
            if (at(mid).sequence() < sequence) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        if (low < RADIUS || at(low).sequence() != sequence
                || at(low - RADIUS).sequence() != sequence - RADIUS) {
            return INVALID;
        }

        final int last = Math.min(size - 1, low + RADIUS);
        if (at(last).sequence() != sequence + last - low) {
            return INVALID;
        }
        return last - low < RADIUS ? WAITING : low;
    }

    private Frame at(final int index) {
        return frames[(start + index) % CAPACITY];
    }
}
