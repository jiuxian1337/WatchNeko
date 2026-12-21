package cc.watchneko.cloud;

import ac.grim.grimac.api.event.EventBus;
import ac.grim.grimac.api.event.events.GrimJoinEvent;
import ac.grim.grimac.api.event.events.GrimQuitEvent;
import ac.grim.grimac.api.plugin.GrimPlugin;
import cc.watchneko.WatchNekoAPI;
import cc.watchneko.utils.anticheat.LogUtil;

/**
 * Keeps a recording session in step with the player's connection.
 *
 * <p>A recording survives a disconnect by pausing until the player returns. This needs a join/quit event
 * listener: a gap in the samples cannot tell "the player left" from "the player stood still".
 *
 * <p>Installing is idempotent because it runs from the reload path, which fires more than once per process.
 */
public final class RecordingLifecycle {

    private static volatile boolean installed;

    private RecordingLifecycle() {
    }

    /** Subscribes to join/quit. Safe to call repeatedly; only the first call registers anything. */
    public static void install() {
        if (installed) {
            return;
        }

        synchronized (RecordingLifecycle.class) {
            if (installed) {
                return;
            }

            final EventBus bus = WatchNekoAPI.INSTANCE.getEventBus();
            final GrimPlugin plugin = WatchNekoAPI.INSTANCE.getGrimPlugin();
            if (bus == null || plugin == null) {
                // Startup ordering: try again on the next reload rather than throwing out of it.
                return;
            }

            try {
                bus.subscribe(plugin, GrimQuitEvent.class, event -> {
                    if (event.getUser() != null) {
                        RecordingSessions.pause(event.getUser().getUniqueId());
                    }
                });
                bus.subscribe(plugin, GrimJoinEvent.class, event -> {
                    if (event.getUser() != null) {
                        RecordingSessions.resume(event.getUser().getUniqueId());
                    }
                });
                installed = true;
            } catch (final RuntimeException error) {
                // Subscription failure is logged; recording still works, paused sessions just do not resume.
                LogUtil.error("Could not subscribe recording lifecycle listener", error);
            }
        }
    }
}
