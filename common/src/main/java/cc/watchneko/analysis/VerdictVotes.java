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
    private int cheatVotes;

    public VerdictVotes(final int windowSize, final int minCheatVotes) {
        this(windowSize, minCheatVotes, 0L);
    }

    public VerdictVotes(final int windowSize, final int minCheatVotes, final long maxAgeNanos) {
        this.windowSize = Math.max(1, windowSize);
        this.minCheatVotes = Math.max(1, Math.min(this.windowSize, minCheatVotes));
        this.maxAgeNanos = Math.max(0L, maxAgeNanos);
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
        return isFull() && cheatVotes() >= minCheatVotes;
    }

    public void clear() {
        votes.clear();
        if (attackTimes != null) {
            attackTimes.clear();
        }
        cheatVotes = 0;
    }
}
