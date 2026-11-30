package cc.watchneko.checks.impl.aim;

/** Accumulates one axis against a single target reference. */
final class AimAlignment {
    private final int sampleLimit;
    private final int minimumClose;
    private final float tolerance;
    private int samples;
    private int close;
    private int tight;
    private double error;
    private int moderateWindows;

    AimAlignment(int sampleLimit, int minimumClose, float tolerance) {
        this.sampleLimit = sampleLimit;
        this.minimumClose = minimumClose;
        this.tolerance = tolerance;
    }

    Match add(float difference) {
        if (difference <= tolerance) {
            close++;
            error += difference;
            if (difference <= tolerance / 8) tight++;
        }
        if (++samples < sampleLimit) return null;

        Match match = null;
        if (close >= minimumClose) {
            if (++moderateWindows >= 2 || 2 * tight >= close) {
                match = new Match(error / close, close);
                moderateWindows = 0;
            }
        } else {
            moderateWindows = 0;
        }
        resetSamples();
        return match;
    }

    void clear() {
        resetSamples();
        moderateWindows = 0;
    }

    private void resetSamples() {
        samples = close = tight = 0;
        error = 0;
    }

    record Match(double average, int close) {}
}
