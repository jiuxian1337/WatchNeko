package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.lists.EvictingList;
import cc.watchneko.utils.math.GrimMath;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@CheckData(name = "ScaffoldE", description = "Short, consistent sneaks during confirmed bridging", setback = -1)
public final class ScaffoldE extends Check {
    private final SneakPattern pattern = new SneakPattern();
    private final Map<Long, PendingSneak> pendingSneaks = new HashMap<>();

    public ScaffoldE(PlayerData player) {
        super(player);
    }

    boolean isTracking() {
        return isEnabled() && !isExemptPermission();
    }

    void onClientTick(long now) {
        if (!isTracking() || !player.isTickingReliablyFor(3)) {
            pattern.reset();
            return;
        }
        report(pattern.tick(now, player.isSneaking));
    }

    Sneak sneakAtPlacement(long now) {
        return isTracking() && player.isTickingReliablyFor(3) ? pattern.sneakAtPlacement(now) : null;
    }

    void onPlaceRequest(long id, long now, boolean standardBridge) {
        pendingSneaks.values().removeIf(pending -> now - pending.nanos() > TimeUnit.MILLISECONDS.toNanos(750));
        Sneak sneak = standardBridge ? sneakAtPlacement(now) : null;
        pendingSneaks.put(id, new PendingSneak(sneak, now));
    }

    void onPlaceConfirmed(ScaffoldPlacement placement) {
        PendingSneak pending = pendingSneaks.remove(placement.id());
        if (isTracking()) {
            report(pattern.confirm(placement, pending));
        } else {
            pattern.reset();
        }
    }

    void breakChain() {
        pattern.breakChain();
    }

    void reset() {
        pattern.reset();
        pendingSneaks.clear();
    }

    private void report(Match match) {
        if (match != null) {
            flagAndAlert(String.format(Locale.ROOT, "std=%.3f, avg=%.3f", match.deviation(), match.average()));
        }
    }

    record Match(double deviation, double average) {
    }

    private record PendingSneak(Sneak sneak, long nanos) {
    }

    static final class Sneak {
        private final long generation;
        private int ticks;
        private long lastUpdate;
        private boolean released;
        private boolean placed;

        Sneak(long generation) {
            this.generation = generation;
        }
    }

    static final class SneakPattern {
        private static final long BRIDGE_WINDOW = TimeUnit.SECONDS.toNanos(4);
        private static final long PLACEMENT_WINDOW = TimeUnit.MILLISECONDS.toNanos(150);
        private final EvictingList<Integer> samples = new EvictingList<>(25);
        private ScaffoldPlacement lastPlacement;
        private Sneak latest;
        private Sneak awaitingRelease;
        private long generation;

        Match confirm(ScaffoldPlacement placement, PendingSneak pending) {
            if (lastPlacement != null) {
                long gap = placement.nanos() - lastPlacement.nanos();
                if (gap <= 0 || gap >= BRIDGE_WINDOW || !placement.support().equals(lastPlacement.placed())) {
                    breakChain();
                }
            }
            Sneak sneak = pending == null ? null : pending.sneak();
            if (sneak == null || sneak.placed || sneak.generation != generation) {
                breakChain();
                return null;
            }
            lastPlacement = placement;
            sneak.placed = true;
            if (sneak.released) {
                return add(sneak.ticks);
            }
            awaitingRelease = sneak;
            return null;
        }

        Sneak sneakAtPlacement(long now) {
            if (latest == null || latest.placed) {
                return null;
            }
            long age = now - latest.lastUpdate;
            if (age >= 0 && age <= PLACEMENT_WINDOW) {
                return latest;
            }
            return null;
        }

        private Match add(int sneakTicks) {
            samples.add(sneakTicks);
            if (!samples.isFull()) {
                return null;
            }
            double deviation = GrimMath.getStandardDeviation(samples);
            double average = GrimMath.getAverage(samples);
            long shortSneaks = samples.stream().filter(ticks -> ticks <= 3).count();
            boolean consistent = shortSneaks >= samples.size() * 0.8;
            samples.clear();
            return consistent && deviation < 3.15 && average < 3.5 ? new Match(deviation, average) : null;
        }

        Match tick(long now, boolean sneaking) {
            if (latest != null && !latest.released && now - latest.lastUpdate > PLACEMENT_WINDOW) {
                reset();
            }
            if (sneaking) {
                if (latest == null || latest.released) {
                    latest = new Sneak(generation);
                }
                latest.ticks++;
                latest.lastUpdate = now;
            } else if (latest != null && !latest.released) {
                latest.released = true;
                latest.lastUpdate = now;
                if (latest == awaitingRelease) {
                    awaitingRelease = null;
                    return add(latest.ticks);
                }
            }
            return null;
        }

        void breakChain() {
            lastPlacement = null;
            awaitingRelease = null;
            samples.clear();
        }

        void reset() {
            generation++;
            latest = null;
            breakChain();
        }
    }
}
