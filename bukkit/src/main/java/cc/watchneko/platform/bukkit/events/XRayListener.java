package cc.watchneko.platform.bukkit.events;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.impl.xray.MiningGeometry;
import cc.watchneko.checks.impl.xray.MiningSample;
import cc.watchneko.checks.impl.xray.XRayProcessor;
import cc.watchneko.checks.impl.xray.XRaySettings;
import cc.watchneko.platform.api.Platform;
import cc.watchneko.platform.bukkit.world.BukkitPlatformWorld;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.util.Vector3i;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public final class XRayListener implements Listener {
    private static final int MAX_BLAST_BLOCKS = 2048;
    private static final int MINING_VEIN_RADIUS = 5;
    private static final int MINING_VEIN_READS = 96;
    private final boolean folia = WatchNekoAPI.INSTANCE.getPlatform() == Platform.FOLIA;
    private final boolean supportsWorldMinHeight = PacketEvents.getAPI().getServerManager().getVersion()
            .isNewerThanOrEquals(ServerVersion.V_1_17);
    private final Map<UUID, XRayWorldHistory> worlds = new HashMap<>();
    private final AtomicLong blastIds = new AtomicLong();
    private XRaySettings generation;

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (event.isAsynchronous()) return;
        Block block = event.getBlock();
        World world = block.getWorld();
        Context context = context(world);
        if (context == null) return;
        long now = System.nanoTime();
        Vector3i position = position(block);
        Player player = event.getPlayer();
        PlayerData data = player.getGameMode() == GameMode.SURVIVAL || player.getGameMode() == GameMode.ADVENTURE
                ? playerData(player) : null;
        var ticket = data == null ? null : new XRayProcessor.PendingBreak(context.settings, context.worldId, position, now);
        if (data != null) data.runSafely(() -> data.checkManager.getXRay().capture(ticket));

        XRayBlockView before = view(world, context, now);
        XRayBlockView.Cell source = before.cell(position);
        if (source == null || source.opening()) {
            deliver(data, ticket, null, true);
            return;
        }
        XRaySettings settings = context.settings;
        var smallTargets = settings.smallVeins().targets();
        XRayBlockView smallBefore = smallTargets.enabled() ? view(world, context, now) : null;
        OreSnapshot ore = settings.tracksFamily(source.family()) ? captureOre(before, smallBefore, settings, position, source, now) : null;
        MiningSample.AirSample nearbyAir = data != null && settings.path().targets().enabled()
                ? pathAir(world, context, before, position, settings.path().fakeCave()) : null;
        Map<Vector3i, XRayBlockView.EnclosedOre> enclosed = source.occluding() && settings.path().targets().enabled()
                ? before.enclosedNeighbors(Set.of(position), settings.path().targets()::includes) : Map.of();
        Map<Vector3i, XRayBlockView.EnclosedOre> enclosedSmall = source.occluding() && smallBefore != null
                ? smallBefore.enclosedNeighbors(Set.of(position), smallTargets::includes) : Map.of();
        XRayWorldHistory.Change change = begin(context, position, source.material(), now);
        if (change == null) {
            deliver(data, ticket, null, true);
            return;
        }
        Map<Long, Long> chunkEpochs = before.chunkEpochs();
        Map<Long, Long> smallChunkEpochs = smallBefore == null ? Map.of() : smallBefore.chunkEpochs();
        UUID miner = player.getUniqueId();
        nextTick(world, position, () -> {
            if (!current(context)) return;
            boolean sameMiningChunks = sameChunks(world, context, chunkEpochs);
            boolean sameSmallChunks = sameChunks(world, context, smallChunkEpochs);
            XRayBlockView after = view(world, context, System.nanoTime());
            XRayBlockView.Cell result = after.cell(position);
            boolean removed = result != null && result.opening();
            MiningSample.Ore discovery = null;
            MiningSample.SmallVein smallVein = null;
            XRayWorldHistory.Outcome outcome;
            synchronized (context.history) {
                sameMiningChunks &= before.hasCurrentChunks();
                sameSmallChunks &= smallBefore == null || smallBefore.hasCurrentChunks();
                var miningKind = XRayWorldHistory.VeinKind.MINING;
                var smallKind = XRayWorldHistory.VeinKind.SMALL;
                boolean miningSeen = ore != null && context.history.hasSeenVein(position, source.material(), miningKind);
                boolean smallSeen = ore != null && context.history.hasSeenVein(position, source.material(), smallKind);
                outcome = context.history.finish(change, material(result), !event.isCancelled(), removed,
                        removed && result.air(), false, ore == null || source.evidence().placed() ? null : source.family(), now);
                if (outcome == XRayWorldHistory.Outcome.CONFIRMED && source.evidence().known() && ore != null) {
                    if (ore.mining != null) {
                        var first = sameMiningChunks ? recordDiscovery(context.history, ore.mining, miningKind, position, miningSeen, now)
                                : MiningSample.Discovery.UNKNOWN;
                        var reveal = ore.exposure != null && ore.exposure.blastId() == 0 && miner.equals(ore.exposure.player())
                                ? reveal(ore.exposure) : null;
                        discovery = new MiningSample.Ore(first, ore.blastEnvironment, ore.pathEnvironment, ore.blast, reveal);
                    }
                    if (ore.small != null) {
                        var first = sameSmallChunks ? recordDiscovery(context.history, ore.small, smallKind, position, smallSeen, now)
                                : MiningSample.Discovery.UNKNOWN;
                        var vein = ore.small.vein;
                        smallVein = new MiningSample.SmallVein(first, vein.members().size(),
                                vein.complete() ? vein.faceConnectedSize(position) : -1, ore.smallEnvironment, reveal(ore.exposure));
                    }
                }
            }
            if (outcome != XRayWorldHistory.Outcome.CONFIRMED) {
                deliver(data, ticket, null, outcome == XRayWorldHistory.Outcome.UNKNOWN);
                return;
            }
            if (!source.evidence().known()) {
                deliver(data, ticket, null, true);
                return;
            }
            if (sameMiningChunks) recordExposures(before, after, enclosed, Set.of(position), 0, miner, now);
            if (sameSmallChunks && smallBefore != null) recordExposures(smallBefore, after, enclosedSmall, Set.of(position), 0, miner, now);
            deliver(data, ticket, new MiningSample(source.material(), discovery, smallVein, sameMiningChunks ? nearbyAir : null), false);
        });
    }

    private @Nullable MiningSample.AirSample pathAir(World world, Context context, XRayBlockView before,
                                                    Vector3i position, XRaySettings.FakeCave alert) {
        // Keep scoring local and independent of the optional alert's scan radius and chunk set.
        var local = before.artificialAir(position, 1);
        if (local == null || !alert.enabled() || alert.radius() == 1) return local;
        var extra = view(world, context, before.nanos()).artificialAir(position, alert.radius());
        return extra == null ? new MiningSample.AirSample(0, 0, local.naturalOpening())
                : new MiningSample.AirSample(extra.artificial(), extra.sampledCells(), local.naturalOpening());
    }

    static OreSnapshot captureOre(XRayBlockView before, @Nullable XRayBlockView smallBefore, XRaySettings settings,
                                  Vector3i position, XRayBlockView.Cell source, long now) {
        VeinSnapshot mining = settings.tracksMiningFamily(source.family())
                ? captureVein(before, position, source, XRayWorldHistory.VeinKind.MINING, MINING_VEIN_RADIUS, MINING_VEIN_READS) : null;
        var smallSettings = settings.smallVeins();
        VeinSnapshot small = smallBefore != null && settings.tracksSmallVeinFamily(source.family())
                ? captureVein(smallBefore, position, source, XRayWorldHistory.VeinKind.SMALL,
                smallSettings.distance(), smallSettings.maxScanBlocks()) : null;
        var environment = new HashMap<XRaySettings.Environment, MiningSample.Environment>();
        var blast = MiningSample.Environment.UNKNOWN;
        var path = MiningSample.Environment.UNKNOWN;
        var smallEnvironment = MiningSample.Environment.UNKNOWN;
        if (mining != null && mining.independent()) {
            blast = environment(before, settings.blast().targets(), position, source, environment);
            path = environment(before, settings.path().targets(), position, source, environment);
        }
        if (small != null && small.independent()) {
            smallEnvironment = environment(smallBefore, smallSettings.targets(), position, source, new HashMap<>());
        }
        var exposure = blast == MiningSample.Environment.ENCLOSED ? blastMatch(before, position, mining.vein, settings.blast(), now) : null;
        return new OreSnapshot(mining, small, blast, path, smallEnvironment, exposure, source.evidence().exposure());
    }

    private static VeinSnapshot captureVein(XRayBlockView before, Vector3i position, XRayBlockView.Cell source,
                                             XRayWorldHistory.VeinKind kind, int radius, int budget) {
        boolean[] seen = {source.evidence().seenVein(kind)};
        boolean[] placed = {source.evidence().placed()};
        MiningGeometry.Vein vein = MiningGeometry.scanVein(position, radius, budget, candidate -> {
                    if (!before.inWorld(candidate)) return MiningGeometry.OreCell.OTHER;
                    XRayBlockView.Cell cell = before.cell(candidate);
                    if (cell == null || !cell.evidence().known()) return MiningGeometry.OreCell.UNKNOWN;
                    if (source.family().equals(cell.evidence().removedFamily())) seen[0] = true;
                    if (!source.family().equals(cell.family())) return MiningGeometry.OreCell.OTHER;
                    seen[0] |= cell.evidence().seenVein(kind);
                    placed[0] |= cell.evidence().placed();
                    return MiningGeometry.OreCell.ORE;
                });
        Map<Vector3i, String> members = new HashMap<>();
        for (Vector3i member : vein.members()) members.put(member, before.cell(member).material());
        return new VeinSnapshot(vein, members, seen[0], placed[0]);
    }

    private static @Nullable MiningSample.Reveal reveal(@Nullable XRayWorldHistory.Exposure exposure) {
        return exposure == null ? null : new MiningSample.Reveal(exposure.opening(), exposure.nanos());
    }

    private static MiningSample.Environment environment(XRayBlockView before, XRaySettings.Targets targets,
            Vector3i position, XRayBlockView.Cell ore, Map<XRaySettings.Environment, MiningSample.Environment> cache) {
        if (!targets.includes(ore.material())) return MiningSample.Environment.UNKNOWN;
        return cache.computeIfAbsent(targets.environment(), limits -> before.environment(position, limits));
    }

    static @Nullable MiningSample.BlastExposure blastMatch(XRayBlockView before, Vector3i position, MiningGeometry.Vein vein,
                                                           XRaySettings.Blast config, long now) {
        if (!before.history().knowsBlastCoverage(now, config)) return null;
        long bestDistance = (long) config.matchRadius() * config.matchRadius();
        XRayWorldHistory.Exposure bestBlast = null;
        for (Vector3i member : vein.members()) {
            long distance = MiningGeometry.distanceSquared(position, member);
            if (distance > bestDistance) continue;
            XRayBlockView.Cell cell = before.cell(member);
            if (!config.targets().includes(cell.material())) continue;
            XRayWorldHistory.Exposure exposure = cell.evidence().exposure();
            if (exposure == null || exposure.blastId() == 0 || now - exposure.nanos() < 0
                    || now - exposure.nanos() >= config.retentionNanos()) continue;
            if (distance < bestDistance || bestBlast == null || exposure.blastId() < bestBlast.blastId()) {
                bestDistance = distance;
                bestBlast = exposure;
            }
        }
        return bestBlast == null ? MiningSample.BlastExposure.NO_MATCH
                : new MiningSample.BlastExposure(bestBlast.blastId(), bestDistance == 0, bestBlast.nanos(), bestBlast.player());
    }

    static MiningSample.Discovery recordDiscovery(XRayWorldHistory history, VeinSnapshot capture,
                                                  XRayWorldHistory.VeinKind kind, Vector3i seed, boolean seen, long now) {
        seen |= capture.previouslyMined;
        if (!seen) {
            for (var member : capture.members.entrySet()) {
                if (history.hasSeenVein(member.getKey(), member.getValue(), kind)) {
                    seen = true;
                    break;
                }
            }
        }
        MiningSample.Discovery type = MiningSample.Discovery.UNKNOWN;
        if (seen) {
            type = MiningSample.Discovery.PREVIOUS;
        } else if (capture.vein.complete() && !capture.placed) {
            type = MiningSample.Discovery.FIRST;
            for (var member : capture.members.entrySet()) {
                if (!member.getKey().equals(seed)) history.markVein(member.getKey(), member.getValue(), kind, now);
            }
        }
        return type;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityBlast(EntityExplodeEvent event) {
        if (event.isAsynchronous()) return;
        UUID originator = event.getEntity() instanceof TNTPrimed tnt && tnt.getSource() instanceof Player player
                ? player.getUniqueId() : null;
        blast(event.getLocation().getWorld(), event.blockList(), event, originator);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBlast(BlockExplodeEvent event) {
        if (!event.isAsynchronous()) blast(event.getBlock().getWorld(), event.blockList(), event, null);
    }

    private void blast(World world, List<Block> blocks, Cancellable event, @Nullable UUID originator) {
        if (blocks.isEmpty()) return;
        Context context = context(world);
        if (context == null) return;
        long now = System.nanoTime();
        if (blocks.size() > MAX_BLAST_BLOCKS) {
            context.history.omitBlast(now);
            return;
        }
        Set<Vector3i> affected = new HashSet<>();
        for (Block block : blocks) affected.add(position(block));
        XRayBlockView before = view(world, context, now);
        Map<Vector3i, XRayBlockView.EnclosedOre> enclosed = before.enclosedNeighbors(affected,
                material -> context.settings.blast().targets().includes(material) || context.settings.smallVeins().targets().includes(material));
        List<BlastedBlock> changes = new ArrayList<>();
        for (Vector3i position : affected) {
            XRayBlockView.Cell cell = before.cell(position);
            if (cell == null || cell.opening()) continue;
            XRayWorldHistory.Change change = begin(context, position, cell.material(), now);
            if (change != null) {
                String family = context.settings.tracksFamily(cell.family()) && !cell.evidence().placed() ? cell.family() : null;
                changes.add(new BlastedBlock(change, family));
            }
        }
        if (changes.isEmpty()) return;
        Map<Long, Long> chunkEpochs = before.chunkEpochs();
        long blastId = blastIds.incrementAndGet();
        nextTick(world, changes.get(0).change.position(), () -> {
            if (!current(context)) return;
            XRayBlockView after = view(world, context, System.nanoTime());
            Set<Vector3i> removed = new HashSet<>();
            for (BlastedBlock block : changes) {
                Vector3i position = block.change.position();
                XRayBlockView.Cell result = after.cell(position);
                boolean opened = result != null && result.opening();
                var outcome = context.history.finish(block.change, material(result), !event.isCancelled(), opened,
                        opened && result.air(), false, block.family, now);
                if (outcome == XRayWorldHistory.Outcome.CONFIRMED) removed.add(position);
            }
            if (sameChunks(world, context, chunkEpochs)) {
                recordExposures(before, after, enclosed, removed, blastId, originator, now);
            }
        });
    }

    static void recordExposures(XRayBlockView before, XRayBlockView after,
            Map<Vector3i, XRayBlockView.EnclosedOre> enclosed, Set<Vector3i> removed, long blastId, @Nullable UUID miner, long now) {
        if (removed.isEmpty()) return;
        XRayWorldHistory history = before.history();
        for (var candidate : enclosed.entrySet()) {
            Vector3i opening = after.confirmExposure(candidate.getKey(), candidate.getValue(), removed);
            if (opening != null) {
                synchronized (history) {
                    if (!before.hasCurrentChunks() || !after.hasCurrentChunks()) return;
                    history.expose(candidate.getKey(), candidate.getValue().material(),
                            new XRayWorldHistory.Exposure(blastId, miner, opening, now));
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (event.isAsynchronous() || !event.canBuild()) return;
        World world = event.getBlock().getWorld();
        Context context = context(world);
        if (context == null) return;
        XRayBlockView before = view(world, context, System.nanoTime());
        List<BlockState> replaced = event instanceof BlockMultiPlaceEvent multi
                ? multi.getReplacedBlockStates() : List.of(event.getBlockReplacedState());
        for (BlockState old : replaced) {
            Vector3i position = new Vector3i(old.getX(), old.getY(), old.getZ());
            XRayBlockView.Cell placed = before.cell(position);
            if (placed == null) continue;
            scheduleReplacement(world, context, position, XRaySettings.materialName(old.getType().name()),
                    placed.material(), before.nanos(), event, 1);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!event.isAsynchronous()) move(event.getBlock().getWorld(), event.getBlocks(), event.getDirection(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!event.isAsynchronous()) move(event.getBlock().getWorld(), event.getBlocks(), event.getDirection(), event);
    }

    private void move(World world, List<Block> blocks, BlockFace direction, Cancellable event) {
        if (blocks.isEmpty()) return;
        Context context = context(world);
        if (context == null) return;
        XRayBlockView before = view(world, context, System.nanoTime());
        Map<Vector3i, String> sources = new HashMap<>();
        Map<Vector3i, String> destinations = new HashMap<>();
        for (Block block : blocks) {
            Vector3i source = position(block);
            XRayBlockView.Cell cell = before.cell(source);
            if (cell == null) continue;
            sources.put(source, cell.material());
            destinations.put(MiningGeometry.offset(source, direction.getModX(), direction.getModY(), direction.getModZ()), cell.material());
        }
        for (var source : sources.entrySet()) {
            if (!destinations.containsKey(source.getKey())) {
                scheduleReplacement(world, context, source.getKey(), source.getValue(), null, before.nanos(), event, 3);
            }
        }
        for (var destination : destinations.entrySet()) {
            XRayBlockView.Cell previous = before.cell(destination.getKey());
            if (previous == null) continue;
            scheduleReplacement(world, context, destination.getKey(), previous.material(), destination.getValue(),
                    before.nanos(), event, 3);
        }
    }

    private void scheduleReplacement(World world, Context context, Vector3i position, String previous,
                                     @Nullable String expected, long now, Cancellable event, int delay) {
        var change = begin(context, position, previous, now);
        if (change == null) return;
        WatchNekoAPI api = WatchNekoAPI.INSTANCE;
        api.getScheduler().getRegionScheduler().runDelayed(api.getGrimPlugin(), new BukkitPlatformWorld(world),
                position.x >> 4, position.z >> 4, () -> {
                    if (!current(context)) return;
                    XRayBlockView.Cell result = view(world, context, System.nanoTime()).cell(position);
                    boolean confirmed = result != null && (expected == null ? !previous.equals(result.material())
                            : expected.equals(result.material()));
                    boolean movedOrPlacedOre = confirmed && expected != null && context.settings.tracksFamily(result.family());
                    boolean opened = confirmed && expected == null && result.air();
                    String removed = confirmed && expected == null
                            && context.settings.tracksFamily(XRaySettings.oreFamily(previous)) ? XRaySettings.oreFamily(previous) : null;
                    var outcome = context.history.finish(change, material(result), !event.isCancelled(), confirmed,
                            opened, movedOrPlacedOre, removed, now);
                    if (outcome != XRayWorldHistory.Outcome.UNCHANGED) {
                        for (Vector3i neighbor : MiningGeometry.faces(position)) context.history.cover(neighbor);
                    }
                }, delay);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        resetPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        resetPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        resetPlayer(event.getEntity());
    }

    private void resetPlayer(Player player) {
        XRaySettings settings = WatchNekoAPI.INSTANCE.getConfigManager().getXRaySettings();
        if (settings == null || !settings.enabled()) return;
        PlayerData data = playerData(player);
        if (data != null) data.runSafely(() -> data.checkManager.getXRay().reset());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public synchronized void onChunkUnload(ChunkUnloadEvent event) {
        XRayWorldHistory history = worlds.get(event.getWorld().getUID());
        if (history != null) history.unloadChunk(event.getChunk().getX(), event.getChunk().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public synchronized void onWorldUnload(WorldUnloadEvent event) {
        XRayWorldHistory history = worlds.get(event.getWorld().getUID());
        if (history != null && generation != null) history.resetTransient(generation.historyNanos());
    }

    private synchronized @Nullable Context context(World world) {
        XRaySettings settings = WatchNekoAPI.INSTANCE.getConfigManager().getXRaySettings();
        if (settings == null) return null;
        if (generation != settings) {
            worlds.values().forEach(history -> history.resetTransient(settings.historyNanos()));
            generation = settings;
        }
        if (!settings.enabled()) return null;
        UUID id = world.getUID();
        XRayWorldHistory history = worlds.computeIfAbsent(id, ignored -> new XRayWorldHistory(settings.historyNanos()));
        return new Context(settings, id, history, history.revision());
    }

    private synchronized boolean current(Context context) {
        return context.settings == WatchNekoAPI.INSTANCE.getConfigManager().getXRaySettings()
                && context.history.revision() == context.revision;
    }

    private static @Nullable XRayWorldHistory.Change begin(Context context, Vector3i position, String material, long now) {
        synchronized (context.history) {
            return context.history.revision() == context.revision ? context.history.begin(position, material, now) : null;
        }
    }

    private XRayBlockView view(World world, Context context, long now) {
        int min = supportsWorldMinHeight ? world.getMinHeight() : 0;
        return new XRayBlockView(context.history, now, min, world.getMaxHeight(), position -> readBlock(world, position, folia));
    }

    static @Nullable XRayBlockView.MaterialState readBlock(World world, Vector3i position, boolean folia) {
        if (!canReadChunk(world, position.x >> 4, position.z >> 4, folia)) return null;
        var material = world.getBlockAt(position.x, position.y, position.z).getType();
        return new XRayBlockView.MaterialState(XRaySettings.materialName(material.name()), material.isOccluding());
    }

    private boolean sameChunks(World world, Context context, Map<Long, Long> epochs) {
        return XRayBlockView.stillObserved(context.history, epochs,
                key -> canReadChunk(world, (int) (key >> 32), (int) key, folia));
    }

    private static boolean canReadChunk(World world, int x, int z, boolean folia) {
        return (!folia || Bukkit.isOwnedByCurrentRegion(world, x, z)) && world.isChunkLoaded(x, z);
    }

    private static void nextTick(World world, Vector3i anchor, Runnable task) {
        WatchNekoAPI api = WatchNekoAPI.INSTANCE;
        api.getScheduler().getRegionScheduler().run(api.getGrimPlugin(), new BukkitPlatformWorld(world),
                anchor.x >> 4, anchor.z >> 4, task);
    }

    private static @Nullable PlayerData playerData(Player player) {
        var user = PacketEvents.getAPI().getPlayerManager().getUser(player);
        return user == null ? null : WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(user);
    }

    private static void deliver(@Nullable PlayerData data, @Nullable XRayProcessor.PendingBreak ticket,
                                @Nullable MiningSample sample, boolean uncertain) {
        if (data != null && ticket != null) data.runSafely(() -> {
            if (WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(data.user) == data) {
                data.checkManager.getXRay().complete(ticket, sample, uncertain);
            }
        });
    }

    private static Vector3i position(Block block) {
        return new Vector3i(block.getX(), block.getY(), block.getZ());
    }

    private static @Nullable String material(@Nullable XRayBlockView.Cell cell) {
        return cell == null ? null : cell.material();
    }

    private record Context(XRaySettings settings, UUID worldId, XRayWorldHistory history, long revision) {}

    private record BlastedBlock(XRayWorldHistory.Change change, @Nullable String family) {}

    record VeinSnapshot(MiningGeometry.Vein vein, Map<Vector3i, String> members, boolean previouslyMined, boolean placed) {
        boolean independent() {
            return vein.complete() && !placed && !previouslyMined;
        }
    }

    record OreSnapshot(@Nullable VeinSnapshot mining, @Nullable VeinSnapshot small,
                       MiningSample.Environment blastEnvironment, MiningSample.Environment pathEnvironment,
                       MiningSample.Environment smallEnvironment, @Nullable MiningSample.BlastExposure blast,
                       @Nullable XRayWorldHistory.Exposure exposure) {}
}
