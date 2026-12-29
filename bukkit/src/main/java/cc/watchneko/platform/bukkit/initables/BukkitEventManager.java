package cc.watchneko.platform.bukkit.initables;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.impl.baritone.Baritone;
import cc.watchneko.checks.impl.scaffolding.ScaffoldProcessor;
import cc.watchneko.manager.init.start.StartableInitable;
import cc.watchneko.platform.bukkit.WatchNekoBukkitLoaderPlugin;
import cc.watchneko.platform.bukkit.events.DamageMitigationEvent;
import cc.watchneko.platform.bukkit.events.PistonEvent;
import cc.watchneko.platform.bukkit.world.BukkitPlatformWorld;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.Vector3i;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;

import java.util.UUID;

public class BukkitEventManager implements StartableInitable, Listener {
    public void start() {
        LogUtil.info("Registering Bukkit piston, damage mitigation and block placement events");

        Bukkit.getPluginManager().registerEvents(new PistonEvent(), WatchNekoBukkitLoaderPlugin.LOADER);
        Bukkit.getPluginManager().registerEvents(new DamageMitigationEvent(), WatchNekoBukkitLoaderPlugin.LOADER);
        Bukkit.getPluginManager().registerEvents(this, WatchNekoBukkitLoaderPlugin.LOADER);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        updatePlayerWorld(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        updatePlayerWorld(event.getPlayer());
    }

    private void updatePlayerWorld(org.bukkit.entity.Player bukkitPlayer) {
        User user = PacketEvents.getAPI().getPlayerManager().getUser(bukkitPlayer);
        PlayerData player = user == null ? null : WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(user);
        if (player != null) {
            player.setCachedWorld(new BukkitPlatformWorld(bukkitPlayer.getWorld()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!event.canBuild()) {
            return;
        }
        User user = PacketEvents.getAPI().getPlayerManager().getUser(event.getPlayer());
        PlayerData player = user == null ? null : WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(user);
        if (player == null) {
            return;
        }
        Baritone baritone = player.checkManager.getBaritone();
        ScaffoldProcessor scaffold = player.checkManager.getBlockPlaceCheck(ScaffoldProcessor.class);
        boolean baritoneEnabled = baritone.isEnabled();
        Block support = event.getBlockAgainst();
        Block placed = event.getBlockPlaced();
        UUID world = placed.getWorld().getUID();
        Vector3i supportPosition = new Vector3i(support.getX(), support.getY(), support.getZ());
        Vector3i placedPosition = new Vector3i(placed.getX(), placed.getY(), placed.getZ());
        long now = System.nanoTime();
        player.runSafely(() -> {
            if (baritoneEnabled) baritone.onPlaceConfirmed(world, supportPosition, placedPosition, now);
            scaffold.onPlaceConfirmed(world, supportPosition, placedPosition, now);
        });
    }
}
