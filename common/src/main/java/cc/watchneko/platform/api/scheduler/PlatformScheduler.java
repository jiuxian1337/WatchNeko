package cc.watchneko.platform.api.scheduler;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.concurrent.TimeUnit;

/**
 * Cross-platform task scheduler.
 *
 * <p>On Folia, region and entity tasks run on the owning region thread and follow the entity across
 * regions and worlds. On Bukkit and other non-Folia platforms, region and entity scheduling runs
 * synchronously on the main server thread, like the global region scheduler.
 */
public interface PlatformScheduler {
    /**
     * Converts a time value to server ticks (1 tick = 50 ms).
     *
     * @param time     the time to convert
     * @param timeUnit the unit of {@code time}
     * @return the time in ticks
     */
    static long convertTimeToTicks(long time, TimeUnit timeUnit) {
        return timeUnit.toMillis(time) / 50;
    }

    /**
     * Converts a tick count to the requested time unit.
     *
     * @param ticks    the number of ticks
     * @param timeUnit the unit of the result
     * @return the converted time
     */
    static long convertTicksToTime(long ticks, TimeUnit timeUnit) {
        long millis = ticks * 50L;
        return timeUnit.convert(millis, TimeUnit.MILLISECONDS);
    }

    /**
     * Returns the async task scheduler.
     *
     * <p>Tasks run off the server tick thread; they must be thread-safe and must not touch platform
     * APIs that require synchronous execution.
     *
     * @return the async task scheduler
     */
    @NonNull
    AsyncScheduler getAsyncScheduler();

    /**
     * Returns the global region task scheduler.
     *
     * <p>Runs on the global region thread on Folia and on the main server thread elsewhere.
     *
     * @return the global region scheduler
     */
    @NonNull
    GlobalRegionScheduler getGlobalRegionScheduler();

    /**
     * Returns the entity task scheduler.
     *
     * <p>On Folia, tasks run on the region thread that owns the entity and follow it across regions and
     * worlds; the retired callback handles removal. On non-Folia platforms this is synchronous.
     *
     * @return the entity task scheduler
     */
    @NonNull
    EntityScheduler getEntityScheduler();

    /**
     * Returns the region task scheduler.
     *
     * <p>On Folia, tasks run on the region thread that owns the location. Not for entity work, since
     * entities can move between regions; use {@link #getEntityScheduler()}. On non-Folia platforms this
     * is synchronous.
     *
     * @return the region task scheduler
     */
    @NonNull
    RegionScheduler getRegionScheduler();
}
