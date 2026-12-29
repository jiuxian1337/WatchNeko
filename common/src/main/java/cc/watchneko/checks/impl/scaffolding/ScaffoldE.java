package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.lists.EvictingList;
import cc.watchneko.utils.math.GrimMath;
import com.github.retrooper.packetevents.protocol.item.enchantment.type.EnchantmentTypes;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@CheckData(name = "ScaffoldE", description = "Short, consistent sneaks during confirmed bridging", setback = -1)
public final class ScaffoldE extends Check {
    private static final long BRIDGE_WINDOW = TimeUnit.SECONDS.toNanos(4);
    private static final long PLACEMENT_WINDOW = TimeUnit.MILLISECONDS.toNanos(150);

    private final EvictingList<Integer> samples = new EvictingList<>(25);
    private final Map<Long, PendingSneak> pendingSneaks = new HashMap<>();
    private ScaffoldPlacement lastPlacement;
    private Sneak latest;
    private Sneak awaitingRelease;
    private long generation;

    public ScaffoldE(PlayerData player) {
        super(player);
    }

    boolean isTracking() {
        return isEnabled() && !isExemptPermission();
    }

    void onClientTick(long now) {
        if (!isTracking() || !player.isTickingReliablyFor(3)
                || player.inventory.getLeggings().getEnchantmentLevel(EnchantmentTypes.SWIFT_SNEAK) > 0) {
            resetPattern();
            return;
        }
        if (latest != null && !latest.released && now - latest.lastUpdate > PLACEMENT_WINDOW) {
            resetPattern();
        }
        if (player.isSneaking) {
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
                recordSneak(latest.ticks);
            }
        }
    }

    void onPlaceRequest(long id, long now, boolean standardBridge) {
        pendingSneaks.values().removeIf(pending -> now - pending.nanos() > TimeUnit.MILLISECONDS.toNanos(750));
        Sneak sneak = null;
        if (standardBridge && isTracking() && player.isTickingReliablyFor(3)
                && latest != null && !latest.placed) {
            long age = now - latest.lastUpdate;
            if (age >= 0 && age <= PLACEMENT_WINDOW) sneak = latest;
        }
        pendingSneaks.put(id, new PendingSneak(sneak, now));
    }

    void onPlaceConfirmed(ScaffoldPlacement placement) {
        PendingSneak pending = pendingSneaks.remove(placement.id());
        if (!isTracking()) {
            resetPattern();
            return;
        }
        if (lastPlacement != null) {
            long gap = placement.nanos() - lastPlacement.nanos();
            if (gap <= 0 || gap >= BRIDGE_WINDOW || !placement.support().equals(lastPlacement.placed())) {
                breakChain();
            }
        }
        Sneak sneak = pending == null ? null : pending.sneak();
        if (sneak == null || sneak.placed || sneak.generation != generation) {
            breakChain();
            return;
        }
        lastPlacement = placement;
        sneak.placed = true;
        if (sneak.released) {
            recordSneak(sneak.ticks);
        } else {
            awaitingRelease = sneak;
        }
    }

    private void recordSneak(int sneakTicks) {
        samples.add(sneakTicks);
        if (!samples.isFull()) return;
        double deviation = GrimMath.getStandardDeviation(samples);
        double average = GrimMath.getAverage(samples);
        long shortSneaks = samples.stream().filter(ticks -> ticks <= 3).count();
        boolean consistent = shortSneaks >= samples.size() * 0.8;
        samples.clear();
        if (consistent && deviation < 3.15 && average < 3.5) {
            flagAndAlert(String.format(Locale.ROOT, "std=%.3f, avg=%.3f", deviation, average));
        }
    }

    void breakChain() {
        lastPlacement = null;
        awaitingRelease = null;
        samples.clear();
    }

    private void resetPattern() {
        generation++;
        latest = null;
        breakChain();
    }

    void reset() {
        resetPattern();
        pendingSneaks.clear();
    }

    private record PendingSneak(Sneak sneak, long nanos) {}

    private static final class Sneak {
        private final long generation;
        private int ticks;
        private long lastUpdate;
        private boolean released;
        private boolean placed;

        private Sneak(long generation) {
            this.generation = generation;
        }
    }
}
