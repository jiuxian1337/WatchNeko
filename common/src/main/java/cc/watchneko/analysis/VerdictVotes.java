package cc.watchneko.analysis;

import cc.watchneko.cloud.VerdictLabel;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Turns a run of per-sample verdicts into a single decision about whether to raise a violation.
 *
 * <p>These are the <em>voting</em> thresholds, and they deliberately stay in the plugin's own config:
 * they are an alerting policy belonging to the server owner, not a property of the model. The
 * <em>classification</em> thresholds — the ones that turn a score into a {@link VerdictLabel} — travel
 * with the model version instead, because a different model has a different optimum.
 *
 * <p>A verdict of {@link VerdictLabel#UNCERTAIN} counts as neither evidence nor exoneration; it simply
 * occupies a slot in the window. That is why a run of uncertain verdicts never flags, no matter how long.
 */
public final class VerdictVotes {

    private final Deque<VerdictLabel> votes = new ArrayDeque<>();
    private final Deque<Long> attackTimes;
    private final int windowSize;
    private final int minCheatVotes;
    private final long maxAgeNanos;
    private final int minRotations;
    private final Deque<Coverage> coverage = new ArrayDeque<>();
    private int cheatVotes;
    private int coveredRotations;
    private int suspiciousRotations;
    private long previousAnchor = -1;

    public VerdictVotes(final int windowSize, final int minCheatVotes) {
        this(windowSize, minCheatVotes, 0L);
    }

    public VerdictVotes(final int windowSize, final int minCheatVotes, final long maxAgeNanos) {
        this(windowSize, minCheatVotes, maxAgeNanos, 0);
    }

    public VerdictVotes(final int windowSize, final int minCheatVotes, final long maxAgeNanos, final int minRotations) {
        this.windowSize = Math.max(1, windowSize);
        this.minCheatVotes = Math.max(1, Math.min(this.windowSize, minCheatVotes));
        this.maxAgeNanos = Math.max(0L, maxAgeNanos);
        this.minRotations = Math.max(0, minRotations);
        attackTimes = this.maxAgeNanos > 0 ? new ArrayDeque<>() : null;
    }

    public void add(final VerdictLabel label) {
        add(label, System.nanoTime());
    }

    public void add(final VerdictLabel label, final long attackTime) {
        votes.addLast(label);
        if (label == VerdictLabel.CHEAT_LIKE) {
            cheatVotes++;
        }
        if (attackTimes != null) {
            attackTimes.addLast(attackTime);
            while (attackTime - attackTimes.getFirst() > maxAgeNanos) {
                removeFirst();
            }
        }
        if (votes.size() > windowSize) {
            removeFirst();
        }
    }

    public boolean add(final VerdictLabel label, final long attackTime, final long anchor) {
        if (anchor <= previousAnchor) return false;
        int added = previousAnchor < 0 ? RotationWindow.WINDOW_SIZE
                : (int) Math.min(RotationWindow.WINDOW_SIZE, anchor - previousAnchor);
        previousAnchor = anchor;
        add(label, attackTime);
        if (minRotations > 0) {
            boolean suspicious = label == VerdictLabel.CHEAT_LIKE;
            coverage.addLast(new Coverage(added, suspicious, attackTime));
            coveredRotations += added;
            if (suspicious) suspiciousRotations += added;
            while (maxAgeNanos > 0 && attackTime - coverage.getFirst().attackTime() > maxAgeNanos) {
                removeCoverage(coverage.getFirst().rotations());
            }
            while (coveredRotations > minRotations) {
                removeCoverage(coveredRotations - minRotations);
            }
        }
        return true;
    }

    private void removeCoverage(int excess) {
        Coverage oldest = coverage.removeFirst();
        int removed = Math.min(excess, oldest.rotations());
        if (removed < oldest.rotations()) {
            coverage.addFirst(new Coverage(oldest.rotations() - removed, oldest.suspicious(), oldest.attackTime()));
        }
        coveredRotations -= removed;
        if (oldest.suspicious()) suspiciousRotations -= removed;
    }

    private void removeFirst() {
        if (attackTimes != null) {
            attackTimes.removeFirst();
        }
        if (votes.removeFirst() == VerdictLabel.CHEAT_LIKE) {
            cheatVotes--;
        }
    }

    public boolean isFull() {
        return votes.size() >= windowSize;
    }

    public int cheatVotes() {
        return cheatVotes;
    }

    public int size() {
        return votes.size();
    }

    /** Whether the window is full and carries enough cheat-like verdicts to raise a violation. */
    public boolean shouldFlag() {
        return isFull() && cheatVotes() >= minCheatVotes
                && (minRotations == 0 || coveredRotations == minRotations
                && (long) suspiciousRotations * windowSize >= (long) coveredRotations * minCheatVotes);
    }

    public void clear() {
        votes.clear();
        if (attackTimes != null) {
            attackTimes.clear();
        }
        cheatVotes = 0;
        coverage.clear();
        coveredRotations = 0;
        suspiciousRotations = 0;
    }

    public void reset() {
        clear();
        previousAnchor = -1;
    }

    private record Coverage(int rotations, boolean suspicious, long attackTime) {}
}
