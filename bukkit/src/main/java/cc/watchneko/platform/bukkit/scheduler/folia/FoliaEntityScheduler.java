package cc.watchneko.platform.bukkit.scheduler.folia;

import ac.grim.grimac.api.plugin.GrimPlugin;
import cc.watchneko.platform.api.entity.GrimEntity;
import cc.watchneko.platform.api.scheduler.EntityScheduler;
import cc.watchneko.platform.api.scheduler.TaskHandle;
import cc.watchneko.platform.bukkit.WatchNekoBukkitLoaderPlugin;
import cc.watchneko.platform.bukkit.entity.BukkitEntity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class FoliaEntityScheduler implements EntityScheduler {

    @Override
    public void execute(@NotNull GrimEntity entity, @NotNull GrimPlugin plugin, @NotNull Runnable task, @Nullable Runnable retired, long delay) {
        ((BukkitEntity) entity).getBukkitEntity().getScheduler().execute(WatchNekoBukkitLoaderPlugin.LOADER, task, retired, delay);
    }

    @Override
    public @Nullable TaskHandle run(@NotNull GrimEntity entity, @NotNull GrimPlugin plugin, @NotNull Runnable task, @Nullable Runnable retired) {
        var scheduled = ((BukkitEntity) entity).getBukkitEntity().getScheduler().run(WatchNekoBukkitLoaderPlugin.LOADER, (ignored) -> task.run(), retired);
        return scheduled == null ? null : new FoliaTaskHandle(scheduled);
    }

    @Override
    public @Nullable TaskHandle runDelayed(@NotNull GrimEntity entity, @NotNull GrimPlugin plugin, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks) {
        var scheduled = ((BukkitEntity) entity).getBukkitEntity().getScheduler().runDelayed(WatchNekoBukkitLoaderPlugin.LOADER, (ignored) -> task.run(), retired, delayTicks);
        return scheduled == null ? null : new FoliaTaskHandle(scheduled);
    }

    @Override
    public @Nullable TaskHandle runAtFixedRate(@NotNull GrimEntity entity, @NotNull GrimPlugin plugin, @NotNull Runnable task, @Nullable Runnable retired, long initialDelayTicks, long periodTicks) {
        var scheduled = ((BukkitEntity) entity).getBukkitEntity().getScheduler().runAtFixedRate(WatchNekoBukkitLoaderPlugin.LOADER, (ignored) -> task.run(), retired, initialDelayTicks, periodTicks);
        return scheduled == null ? null : new FoliaTaskHandle(scheduled);
    }
}
