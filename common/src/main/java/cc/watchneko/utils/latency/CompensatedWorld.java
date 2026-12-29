package cc.watchneko.utils.latency;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.change.BlockModification;
import cc.watchneko.utils.chunks.ChunkSectionPool;
import cc.watchneko.utils.chunks.Column;
import cc.watchneko.utils.collisions.CollisionData;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.BlockPrediction;
import cc.watchneko.utils.data.Pair;
import cc.watchneko.utils.data.PistonData;
import cc.watchneko.utils.data.ShulkerData;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.data.packetentity.PacketEntityShulker;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.raycast.RaycastCompleteness;
import cc.watchneko.utils.nmsutil.Collisions;
import cc.watchneko.utils.nmsutil.GetBoundingBox;
import cc.watchneko.utils.nmsutil.Materials;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v1_16.Chunk_v1_9;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.ListPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.PaletteType;
import com.github.retrooper.packetevents.protocol.world.chunk.storage.LegacyFlexibleStorage;
import com.github.retrooper.packetevents.protocol.world.dimension.DimensionType;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.defaulttags.BlockTags;
import com.github.retrooper.packetevents.protocol.world.states.enums.*;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.protocol.world.states.type.StateValue;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;

import java.util.*;

// Inspired by https://github.com/GeyserMC/Geyser/blob/master/connector/src/main/java/org/geysermc/connector/network/session/cache/ChunkCache.java
public class CompensatedWorld {
    public static final ClientVersion blockVersion = PacketEvents.getAPI().getServerManager().getVersion().toClientVersion();
    private static final WrappedBlockState airData = WrappedBlockState.getByGlobalId(blockVersion, 0);
    public final PlayerData player;
    public final cc.watchneko.predictionengine.BlockMotion blockMotion;
    public final Long2ObjectMap<Column> chunks;
    private final Long2ObjectOpenHashMap<SentBlock> sentBlocks = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<Object> pendingColumns = new Long2ObjectOpenHashMap<>();
    private final Map<Long, Long> unknownOutboundColumns = new HashMap<>();
    private final Long2IntOpenHashMap selectionBeforePrediction = new Long2IntOpenHashMap();
    private boolean readSelectionSnapshot;
    private RayRead rayRead;
    private boolean replacingWorld;
    private long outboundBlockRevision;
    private DimensionType sentDimension;
    private String sentWorldName;
    private final java.util.LinkedHashMap<DirtySection, Long> sectionsToShare = new java.util.LinkedHashMap<>();
    // Packet locations for blocks
    public final Set<PistonData> activePistons = new HashSet<>();
    public final Set<ShulkerData> openShulkerBoxes = new HashSet<>();
    // When the player changes the blocks, they track what the server thinks the blocks are
    //
    // Pair of the block position and the owning list TO the actual block
    // The owning list is so that this info can be removed when the final list is processed
    private final Long2ObjectOpenHashMap<BlockPrediction> originalServerBlocks = new Long2ObjectOpenHashMap<>();
    private final Int2ObjectMap<List<Vector3i>> serverIsCurrentlyProcessingThesePredictions = new Int2ObjectAVLTreeMap<>();
    private int confirmedPredictionSequence = -1;
    private final Object2ObjectLinkedOpenHashMap<Pair<Vector3i, DiggingAction>, Vector3d> unackedActions = new Object2ObjectLinkedOpenHashMap<>();
    private final boolean noNegativeBlocks;
    public boolean isRaining = false;
    // 1.17 with datapacks, and 1.18, have negative world offset values
    @Getter
    private int minHeight = 0;
    @Getter
    private int maxHeight = 256;
    // Blocks the client changed while placing or breaking blocks
    private List<Vector3i> currentlyChangedBlocks = new LinkedList<>();
    private boolean isCurrentlyPredicting = false;

    public CompensatedWorld(PlayerData player) {
        this.player = player;
        blockMotion = new cc.watchneko.predictionengine.BlockMotion(player);
        chunks = new Long2ObjectOpenHashMap<>(81, 0.5f);
        noNegativeBlocks = player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_16_4);
    }

    public static long chunkPositionToLong(int x, int z) {
        return ((x & 0xFFFFFFFFL) << 32L) | (z & 0xFFFFFFFFL);
    }

    private static BaseChunk create() {
        if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_18)) {
            return new Chunk_v1_18();
        } else if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_16)) {
            return new Chunk_v1_9(0, DataPalette.createForChunk());
        }
        return new Chunk_v1_9(0, new DataPalette(new ListPalette(4), new LegacyFlexibleStorage(4, 4096), PaletteType.CHUNK));
    }

    public void startPredicting() {
        if (player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_18_2))
            return; // No predictions
        this.isCurrentlyPredicting = true;
    }

    public void handlePredictionConfirmation(int prediction) {
        confirmedPredictionSequence = Math.max(confirmedPredictionSequence, prediction);
        for (Iterator<Int2ObjectMap.Entry<List<Vector3i>>> it = serverIsCurrentlyProcessingThesePredictions.int2ObjectEntrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, List<Vector3i>> iter = it.next();
            if (iter.getKey() <= prediction) {
                if (player.movementSimulation.isUnified()) applyConfirmedBlockChanges(iter.getValue());
                else applyBlockChanges(iter.getValue());
                it.remove();
            } else {
                break;
            }
        }
    }

    public boolean canPredictSequence(int sequence) {
        return !replacingWorld && (confirmedPredictionSequence < 0 || sequence > confirmedPredictionSequence);
    }

    public void handleBlockBreakAck(Vector3i blockPos, int blockState, DiggingAction action, boolean accepted) {
        var key = new Pair<>(blockPos, action);
        if (!accepted || action != DiggingAction.START_DIGGING || !unackedActions.containsKey(key)) {
            Runnable restore = () -> {
                Vector3d playerPos = unackedActions.remove(key);
                handleAck(blockPos, blockState, playerPos);
            };
            if (player.movementSimulation.isUnified()) restore.run();
            else {
                player.sendTransaction();
                player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), restore);
            }
        } else {
            unackedActions.remove(key);
        }

        Runnable trim = () -> {
            while (unackedActions.size() >= 50) {
                this.unackedActions.removeFirst();
            }
        };
        if (player.movementSimulation.isUnified()) trim.run();
        else player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), trim);
    }

    private void applyBlockChanges(List<Vector3i> toApplyBlocks) {
        player.sendTransaction();
        player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), () -> applyConfirmedBlockChanges(toApplyBlocks));
    }

    private void applyConfirmedBlockChanges(List<Vector3i> toApplyBlocks) {
        for (Vector3i vector3i : toApplyBlocks) {
            BlockPrediction predictionData = originalServerBlocks.get(vector3i.getSerializedPosition());

            // We are the last to care about this prediction, remove it to stop memory leak
            // Block changes are allowed to execute out of order, because it actually doesn't matter
            if (predictionData != null && predictionData.getForBlockUpdate() == toApplyBlocks) {
                originalServerBlocks.remove(vector3i.getSerializedPosition());
                handleAck(vector3i, predictionData.getOriginalBlockId(), predictionData.getPlayerPosition());
            }
        }
    }

    private void handleAck(Vector3i vector3i, int originalBlockId, Vector3d playerPosition) {
        // If we need to change the world block state
        if (getBlock(vector3i).getGlobalId() != originalBlockId) {
            player.blockHistory.add(
                    new BlockModification(
                            getBlock(vector3i),
                            WrappedBlockState.getByGlobalId(originalBlockId),
                            vector3i,
                            WatchNekoAPI.INSTANCE.getTickManager().currentTick,
                            BlockModification.Cause.HANDLE_NETTY_SYNC_TRANSACTION
                    )
            );
            updateBlock(vector3i.getX(), vector3i.getY(), vector3i.getZ(), originalBlockId);
            WrappedBlockState state = WrappedBlockState.getByGlobalId(blockVersion, originalBlockId);

            // The player will teleport themselves if they get stuck in the reverted block
            if (playerPosition != null && CollisionData.getData(state.getType()).getMovementCollisionBox(player, player.getClientVersion(), state, vector3i.getX(), vector3i.getY(), vector3i.getZ()).isIntersected(player.boundingBox)) {
                player.lastX = player.x;
                player.lastY = player.y;
                player.lastZ = player.z;
                player.x = playerPosition.getX();
                player.y = playerPosition.getY();
                player.z = playerPosition.getZ();
                player.boundingBox = GetBoundingBox.getCollisionBoxForPlayer(player, player.x, player.y, player.z);
            }
        }
    }

    public void handleBlockBreakPrediction(WrapperPlayClientPlayerDigging digging) {
        // 1.14.4 intentional and correct, do not change it to 1.14
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_14_4) && player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_18_2)) {
            unackedActions.put(new Pair<>(digging.getBlockPosition(), digging.getAction()), new Vector3d(player.x, player.y, player.z));
        }
    }

    public void stopPredicting(int confirmationId) {
        if (player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_18_2))
            return; // No predictions
        this.isCurrentlyPredicting = false; // We aren't in a block place or use item

        if (this.currentlyChangedBlocks.isEmpty()) return; // Nothing to change

        List<Vector3i> toApplyBlocks = this.currentlyChangedBlocks; // We must now track the client applying the server predicted blocks
        this.currentlyChangedBlocks = new LinkedList<>(); // Reset variable without changing original

        // We don't need to simulate any packets, it is native to the version we are on
        if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_19)) {
            serverIsCurrentlyProcessingThesePredictions.put(confirmationId, toApplyBlocks);
        } else {
            // ViaVersion is updated and runs tasks with bukkit which is correct
            // So we must wait for the bukkit thread to start ticking so via can "confirm" it.
            //
            // no need to support Folia on this one because Folia is 1.19+ only
            WatchNekoAPI.INSTANCE.getScheduler().getGlobalRegionScheduler().run(WatchNekoAPI.INSTANCE.getGrimPlugin(), () -> {
                // And then we jump back to the netty thread to simulate that Via sent the confirmation
                player.runSafely(() -> applyBlockChanges(toApplyBlocks));
            });
        }
    }

    public boolean isNearHardEntity(SimpleCollisionBox playerBox) {
        for (PacketEntity entity : player.compensatedEntities.entityMap.values()) {
            if ((entity.isBoat || entity.type == EntityTypes.SHULKER || entity.isHappyGhast) && player.compensatedEntities.self.getRiding() != entity) {
                SimpleCollisionBox box = entity.getPossibleCollisionBoxes();
                if (box.isIntersected(playerBox)) {
                    return true;
                }
            }
        }

        // Also block entities
        for (ShulkerData data : openShulkerBoxes) {
            SimpleCollisionBox shulkerCollision = data.getCollision();
            if (playerBox.isCollided(shulkerCollision)) {
                return true;
            }
        }

        // Pistons are a block entity.
        for (PistonData data : activePistons) {
            for (SimpleCollisionBox box : data.boxes) {
                if (playerBox.isCollided(box)) {
                    return true;
                }
            }
        }

        return false;
    }

    public void updateBlock(Vector3i pos, WrappedBlockState state) {
        updateBlock(pos.getX(), pos.getY(), pos.getZ(), state.getGlobalId());
    }

    public void updateBlock(int x, int y, int z, int combinedID) {
        Vector3i asVector = new Vector3i(x, y, z);
        BlockPrediction prediction = originalServerBlocks.get(asVector.getSerializedPosition());

        if (isCurrentlyPredicting) {
            if (player.movementSimulation.isUnified() && !selectionBeforePrediction.containsKey(asVector.getSerializedPosition())) {
                selectionBeforePrediction.put(asVector.getSerializedPosition(), getBlock(x, y, z).getGlobalId());
            }
            if (prediction == null) {
                originalServerBlocks.put(asVector.getSerializedPosition(), new BlockPrediction(currentlyChangedBlocks, asVector, getBlock(asVector).getGlobalId(), new Vector3d(player.x, player.y, player.z))); // Remember server controlled block type
            } else {
                prediction.setForBlockUpdate(currentlyChangedBlocks); // Block existing there was placed by client, mark block to have a new prediction
            }
            currentlyChangedBlocks.add(asVector);
        }

        if (!isCurrentlyPredicting && prediction != null) {
            // Server has a more up-to-date block, although client is more recent, replace the original serialized position
            prediction.setOriginalBlockId(combinedID);
            return;
        }

        Column column = getChunk(x >> 4, z >> 4);

        // Apply 1.17 expanded world offset
        int offsetY = y - minHeight;

        if (column != null) {
            if (column.chunks().length <= (offsetY >> 4) || (offsetY >> 4) < 0) return;

            int sectionIndex = offsetY >> 4;
            BaseChunk chunk = column.chunks()[sectionIndex];

            if (chunk == null) {
                chunk = create();
                column.chunks()[offsetY >> 4] = chunk;

                // Sets entire chunk to air
                // This glitch/feature occurs due to the palette size being 0 when we first create a chunk section
                // Meaning that all blocks in the chunk will refer to palette #0, which we are setting to air
                chunk.set(null, 0, 0, 0, 0);
            }

            WrappedBlockState previousState = chunk.get(blockVersion, x & 0xF, offsetY & 0xF, z & 0xF);
            WrappedBlockState newState = WrappedBlockState.getByGlobalId(blockVersion, combinedID);

            // A resync that rewrites the same block is not a change.
            // Treating it as one would hand out the wall-hit exemption and a point-three
            // recalculation for free, so only process real changes.
            if (previousState.getGlobalId() != combinedID) {
                // The method also gets called for the previous state before replacement
                player.pointThreeEstimator.handleChangeBlock(x, y, z, previousState);

                column.sectionForWrite(sectionIndex).set(blockVersion, x & 0xF, offsetY & 0xF, z & 0xF, combinedID);
                if (player.movementSimulation.isUnified()) {
                    blockMotion.blockReplaced(asVector, newState);
                    var dirty = new DirtySection(chunkPositionToLong(x >> 4, z >> 4), sectionIndex);
                    sectionsToShare.remove(dirty);
                    sectionsToShare.put(dirty, System.nanoTime());
                }

                // Handle stupidity such as fluids changing in idle ticks.
                player.pointThreeEstimator.handleChangeBlock(x, y, z, newState);
            }
        }
    }

    public void tickOpenable(int blockX, int blockY, int blockZ) {
        final WrappedBlockState data = getBlock(blockX, blockY, blockZ);
        final StateType type = data.getType();
        if (Materials.isClientSideOpenableDoor(type, player.getClientVersion())) {
            WrappedBlockState otherDoor = getBlock(blockX,
                    blockY + (data.getHalf() == Half.LOWER ? 1 : -1), blockZ);

            if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_13)) {
                if (BlockTags.DOORS.contains(otherDoor.getType())) {
                    otherDoor.setOpen(!otherDoor.isOpen());
                    updateBlock(blockX, blockY + (data.getHalf() == Half.LOWER ? 1 : -1), blockZ, otherDoor.getGlobalId());
                }
                data.setOpen(!data.isOpen());
                updateBlock(blockX, blockY, blockZ, data.getGlobalId());
            } else {
                // 1.12 attempts to change the bottom half of the door first
                if (data.getHalf() == Half.LOWER) {
                    data.setOpen(!data.isOpen());
                    updateBlock(blockX, blockY, blockZ, data.getGlobalId());
                } else if (BlockTags.DOORS.contains(otherDoor.getType()) && otherDoor.getHalf() == Half.LOWER) {
                    // Then tries setting the first bit of whatever is below it, disregarding its type
                    otherDoor.setOpen(!otherDoor.isOpen());
                    updateBlock(blockX, blockY - 1, blockZ, otherDoor.getGlobalId());
                }
            }
        } else if (Materials.isClientSideOpenableTrapdoor(type, player.getClientVersion()) || BlockTags.FENCE_GATES.contains(type)) {
            // Take 12 most significant bytes -> the material ID.  Combine them with the new block magic data.
            data.setOpen(!data.isOpen());
            updateBlock(blockX, blockY, blockZ, data.getGlobalId());
        } else if (BlockTags.BUTTONS.contains(type)) {
            data.setPowered(true);
            updateBlock(blockX, blockY, blockZ, data.getGlobalId());
        }
    }

    public void tickPlayerInPistonPushingArea() {
        player.uncertaintyHandler.tick();
        // Occurs on player login
        if (player.boundingBox == null) return;

        SimpleCollisionBox expandedBB = GetBoundingBox.getBoundingBoxFromPosAndSize(player, player.lastX, player.lastY, player.lastZ, 0.001f, 0.001f);
        expandedBB.expandToAbsoluteCoordinates(player.x, player.y, player.z);
        SimpleCollisionBox playerBox = expandedBB.copy().expand(1);

        double modX = 0;
        double modY = 0;
        double modZ = 0;

        for (PistonData data : activePistons) {
            for (SimpleCollisionBox box : data.boxes) {
                if (playerBox.isCollided(box)) {
                    if (data.hasSlimeBlock || (data.hasHoneyBlock && player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_14_4))) {
                        player.uncertaintyHandler.slimePistonBounces.add(data.direction);
                    }
                    if (player.movementSimulation.isUnified() && !data.hasHoneyBlock && blockMotion.hasPiston(data.base)) break;

                    modX = Math.max(modX, Math.abs(data.direction.getModX() * 0.51D));
                    modY = Math.max(modY, Math.abs(data.direction.getModY() * 0.51D));
                    modZ = Math.max(modZ, Math.abs(data.direction.getModZ() * 0.51D));

                    playerBox.expandMax(modX, modY, modZ);
                    playerBox.expandMin(modX * -1, modY * -1, modZ * -1);

                    break;
                }
            }
        }

        for (ShulkerData data : openShulkerBoxes) {
            if (player.movementSimulation.isUnified()
                    && (data.entity != null || blockMotion.hasLid(data.blockPos))) continue;
            SimpleCollisionBox shulkerCollision = data.getCollision();

            BlockFace direction;
            if (data.entity == null) {
                WrappedBlockState state = getBlock(data.blockPos.getX(), data.blockPos.getY(), data.blockPos.getZ());
                direction = state.getFacing();
            } else {
                direction = ((PacketEntityShulker) data.entity).facing.getOppositeFace();
            }

            if (direction == null) direction = BlockFace.UP; // default state

            // Change negative corner in expansion as the direction is negative
            // We don't bother differentiating shulker entities and shulker boxes
            // I guess players can cheat to get an extra 0.49 of Y height on shulker boxes, I don't care.
            if (direction.getModX() == -1 || direction.getModY() == -1 || direction.getModZ() == -1) {
                shulkerCollision.expandMin(direction.getModX(), direction.getModY(), direction.getModZ());
            } else {
                shulkerCollision.expandMax(direction.getModX(), direction.getModY(), direction.getModZ());
            }

            if (playerBox.isCollided(shulkerCollision)) {
                modX = Math.max(modX, Math.abs(direction.getModX() * 0.51D));
                modY = Math.max(modY, Math.abs(direction.getModY() * 0.51D));
                modZ = Math.max(modZ, Math.abs(direction.getModZ() * 0.51D));

                playerBox.expandMax(modX, modY, modZ);
                playerBox.expandMin(-modX, -modY, -modZ);

                player.uncertaintyHandler.isSteppingNearShulker = true;
            }
        }

        player.uncertaintyHandler.pistonX.add(modX);
        player.uncertaintyHandler.pistonY.add(modY);
        player.uncertaintyHandler.pistonZ.add(modZ);

        removeInvalidPistonLikeStuff(0);
    }

    public void removeInvalidPistonLikeStuff(int transactionId) {
        // Tick the pistons and remove them if they can no longer exist
        if (transactionId != 0) {
            activePistons.removeIf(data -> data.lastTransactionSent < transactionId);
            openShulkerBoxes.removeIf(data -> data.isClosing && data.lastTransactionSent < transactionId);
        } else {
            activePistons.removeIf(PistonData::tickIfGuaranteedFinished);
            openShulkerBoxes.removeIf(ShulkerData::tickIfGuaranteedFinished);
        }
        // Remove if a shulker is not in this block position anymore
        openShulkerBoxes.removeIf(box -> {
            if (box.blockPos != null) { // Block is no longer valid
                return !Materials.isShulker(getBlock(box.blockPos).getType());
            } else { // Entity is no longer valid
                return !player.compensatedEntities.entityMap.containsValue(box.entity);
            }
        });
    }

    public WrappedBlockState getBlock(Vector3i position) {
        return getBlock(position.x, position.y, position.z);
    }

    public WrappedBlockState getBlock(int x, int y, int z) {
        BaseChunk section = null;
        if (rayRead != null) {
            if (replacingWorld) return rayRead.missing(RaycastCompleteness.WORLD_REPLACEMENT);
            if (y < minHeight || y >= maxHeight || noNegativeBlocks && y < 0) return airData;
            long key = chunkPositionToLong(x >> 4, z >> 4);
            if (unknownOutboundColumns.containsKey(key)) return rayRead.missing(RaycastCompleteness.WORLD_PACKET_UNVERIFIED);
            if (pendingColumns.containsKey(key)) return rayRead.missing(RaycastCompleteness.PENDING_COLUMN);
            Column column = chunks.get(key);
            if (column == null) return rayRead.missing(RaycastCompleteness.UNLOADED_CHUNK);
            int index = (y - minHeight) >> 4;
            if (index >= column.chunks().length) return rayRead.missing(RaycastCompleteness.MISSING_SECTION);
            section = column.chunks()[index];
            if (!sentBlocks.isEmpty() && sentBlocks.containsKey(new Vector3i(x, y, z).getSerializedPosition())) {
                return rayRead.missing(RaycastCompleteness.PENDING_BLOCK);
            }
            // Full 1.8 columns omit all-air sections. Partial packets only merge into cached columns.
            if (section == null) return blockVersion == ClientVersion.V_1_8 ? airData
                    : rayRead.missing(RaycastCompleteness.MISSING_SECTION);
        }
        if (noNegativeBlocks && y < 0) return airData;
        if (readSelectionSnapshot && !selectionBeforePrediction.isEmpty()) {
            int state = selectionBeforePrediction.getOrDefault(new Vector3i(x, y, z).getSerializedPosition(), -1);
            if (state >= 0) return WrappedBlockState.getByGlobalId(blockVersion, state);
        }

        return section == null ? getMovementBlock(x, y, z) : readSection(section, x, y - minHeight, z);
    }

    private WrappedBlockState getMovementBlock(int x, int y, int z) {
        Column column = getChunk(x >> 4, z >> 4);
        y -= minHeight;
        if (column == null || y < 0 || (y >> 4) >= column.chunks().length) return airData;
        BaseChunk chunk = column.chunks()[y >> 4];
        return chunk == null ? airData : readSection(chunk, x, y, z);
    }

    private WrappedBlockState readSection(BaseChunk chunk, int x, int y, int z) {
        try {
            return chunk.get(blockVersion, x & 0xF, y & 0xF, z & 0xF);
        } catch (Exception ignored) {
            return rayRead == null ? airData : rayRead.missing(RaycastCompleteness.READ_FAILED);
        }
    }

    // Not direct power into a block
    // Trapped chests give power but there's no packet to the client to actually apply this... ignore trapped chests
    // just like mojang did!
    public int getRawPowerAtState(BlockFace face, int x, int y, int z) {
        WrappedBlockState block = getBlock(x, y, z);

        if (block.getType() == StateTypes.REDSTONE_BLOCK) {
            return 15;
        } else if (block.getType() == StateTypes.DETECTOR_RAIL) { // Rails have directional requirement
            return block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.REDSTONE_TORCH) {
            return face != BlockFace.UP && block.isLit() ? 15 : 0;
        } else if (block.getType() == StateTypes.REDSTONE_WIRE) {
            BlockFace needed = face.getOppositeFace();

            BlockFace badOne = needed.getCW();
            BlockFace badTwo = needed.getCCW();

            boolean isPowered = false;
            if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_13)) {
                switch (needed) {
                    case DOWN:
                        isPowered = true;
                        break;
                    case NORTH:
                        isPowered = block.getNorth() == North.TRUE;
                        if (isPowered && (badOne == BlockFace.NORTH || badTwo == BlockFace.NORTH)) {
                            return 0;
                        }
                        break;
                    case SOUTH:
                        isPowered = block.getSouth() == South.TRUE;
                        if (isPowered && (badOne == BlockFace.SOUTH || badTwo == BlockFace.SOUTH)) {
                            return 0;
                        }
                        break;
                    case WEST:
                        isPowered = block.getWest() == West.TRUE;
                        if (isPowered && (badOne == BlockFace.WEST || badTwo == BlockFace.WEST)) {
                            return 0;
                        }
                        break;
                    case EAST:
                        isPowered = block.getEast() == East.TRUE;
                        if (isPowered && (badOne == BlockFace.EAST || badTwo == BlockFace.EAST)) {
                            return 0;
                        }
                        break;
                }
            } else {
                isPowered = true; // whatever, just go off the block's power to see if it connects
            }

            return isPowered ? block.getPower() : 0;
        } else if (block.getType() == StateTypes.REDSTONE_WALL_TORCH) {
            return block.getFacing() != face && block.isLit() ? 15 : 0;
        } else if (block.getType() == StateTypes.DAYLIGHT_DETECTOR) {
            return block.getPower();
        } else if (block.getType() == StateTypes.OBSERVER) {
            return block.getFacing() == face && block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.REPEATER) {
            return block.getFacing() == face && block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.LECTERN) {
            return block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.TARGET) {
            return block.getPower();
        }

        return 0;
    }

    // Redstone can power blocks indirectly by directly powering a block next to the block to power
    public int getDirectSignalAtState(BlockFace face, int x, int y, int z) {
        WrappedBlockState block = getBlock(x, y, z);

        if (block.getType() == StateTypes.DETECTOR_RAIL) { // Rails hard power block below itself
            boolean isPowered = (boolean) block.getInternalData().getOrDefault(StateValue.POWERED, false);
            return face == BlockFace.UP && isPowered ? 15 : 0;
        } else if (block.getType() == StateTypes.REDSTONE_TORCH) {
            return face != BlockFace.UP && block.isLit() ? 15 : 0;
        } else if (block.getType() == StateTypes.LEVER || BlockTags.BUTTONS.contains(block.getType())) {
            return block.getFacing().getOppositeFace() == face && block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.REDSTONE_WALL_TORCH) {
            return face == BlockFace.DOWN && block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.LECTERN) {
            return face == BlockFace.UP && block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.OBSERVER) {
            return block.getFacing() == face && block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.REPEATER) {
            return block.getFacing() == face && block.isPowered() ? 15 : 0;
        } else if (block.getType() == StateTypes.REDSTONE_WIRE) {
            BlockFace needed = face.getOppositeFace();

            BlockFace badOne = needed.getCW();
            BlockFace badTwo = needed.getCCW();

            boolean isPowered = false;
            switch (needed) {
                case DOWN:
                case UP:
                    break;
                case NORTH:
                    isPowered = block.getNorth() == North.TRUE;
                    if (isPowered && (badOne == BlockFace.NORTH || badTwo == BlockFace.NORTH)) {
                        return 0;
                    }
                    break;
                case SOUTH:
                    isPowered = block.getSouth() == South.TRUE;
                    if (isPowered && (badOne == BlockFace.SOUTH || badTwo == BlockFace.SOUTH)) {
                        return 0;
                    }
                    break;
                case WEST:
                    isPowered = block.getWest() == West.TRUE;
                    if (isPowered && (badOne == BlockFace.WEST || badTwo == BlockFace.WEST)) {
                        return 0;
                    }
                    break;
                case EAST:
                    isPowered = block.getEast() == East.TRUE;
                    if (isPowered && (badOne == BlockFace.EAST || badTwo == BlockFace.EAST)) {
                        return 0;
                    }
                    break;
            }

            return isPowered ? block.getPower() : 0;
        }

        return 0;
    }

    public Column getChunk(int chunkX, int chunkZ) {
        long chunkPosition = chunkPositionToLong(chunkX, chunkZ);
        return chunks.get(chunkPosition);
    }

    public boolean isChunkLoaded(int chunkX, int chunkZ) {
        long chunkPosition = chunkPositionToLong(chunkX, chunkZ);
        return chunks.containsKey(chunkPosition);
    }

    /** Tracks the owner and all indirect getBlock reads inside a shape factory. */
    public static final class RayRead {
        @Getter private RaycastCompleteness failure;

        private WrappedBlockState missing(RaycastCompleteness reason) {
            if (failure == null) failure = reason;
            return airData;
        }
    }

    public <T> T withRayRead(java.util.function.Function<RayRead, T> query) {
        return withBlockRead(player.movementSimulation.isUnified(), query);
    }

    public <T> T withCurrentBlockRead(java.util.function.Function<RayRead, T> query) {
        return withBlockRead(false, query);
    }

    public @Nullable WrappedBlockState getKnownBlock(Vector3i position) {
        return withCurrentBlockRead(read -> {
            var state = getBlock(position);
            return read.getFailure() == null ? state : null;
        });
    }

    private <T> T withBlockRead(boolean selection, java.util.function.Function<RayRead, T> query) {
        RayRead previous = rayRead;
        boolean previousSelection = readSelectionSnapshot;
        rayRead = new RayRead();
        readSelectionSnapshot = selection;
        try {
            return query.apply(rayRead);
        } finally {
            rayRead = previous;
            readSelectionSnapshot = previousSelection;
        }
    }

    public void addToCache(Column chunk, int chunkX, int chunkZ) {
        long chunkPosition = chunkPositionToLong(chunkX, chunkZ);
        player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), () -> chunks.put(chunkPosition, chunk));
    }

    public void invalidateOutboundBlockEvidence(int chunkX, int chunkZ) {
        long position = chunkPositionToLong(chunkX, chunkZ);
        player.movementReceipts.packetWritten(() -> {
            unknownOutboundColumns.put(position, ++outboundBlockRevision);
            player.compensatedEntities.playerPickPositions.invalidateDisplacement();
            player.compensatedEntities.entityPickPositions.invalidateAll();
        }, receipt -> {});
    }

    public void trackServerBlocks(List<SentBlock> updates) {
        boolean trackDisplacement = PlayerPickPositions.enabled(player);
        player.movementReceipts.packetWritten(() -> {
            for (SentBlock update : updates) {
                sentBlocks.put(update.position.getSerializedPosition(), update);
                if (trackDisplacement && update.stateId != 0
                        && WrappedBlockState.getByGlobalId(blockVersion, update.stateId, false).getType() == StateTypes.MOVING_PISTON) {
                    player.compensatedEntities.playerPickPositions.recordDisplacementColumn(update.position.x >> 4, update.position.z >> 4);
                    player.compensatedEntities.entityPickPositions.invalidateAll();
                }
            }
        }, receipt -> {
            for (SentBlock update : updates) {
                long key = update.position.getSerializedPosition();
                if (sentBlocks.get(key) == update) sentBlocks.remove(key);
                updateBlock(update.position.x, update.position.y, update.position.z, update.stateId);
            }
        });
    }

    public void trackServerColumn(int x, int z, BaseChunk[] sections, boolean full) {
        long position = chunkPositionToLong(x, z);
        Object pending = new Object();
        boolean nativePick = PlayerPickPositions.enabled(player);
        var picks = player.compensatedEntities.playerPickPositions;
        var columnReceipt = nativePick && full ? new PlayerPickPositions.ColumnReceipt[1] : null;
        var unknownRevision = new Long[1];
        boolean possibleDisplacement = sections != null && nativePick && ChunkSectionPool.mayContainMovingPiston(sections);
        player.movementReceipts.packetWritten(() -> {
            pendingColumns.put(position, pending);
            unknownRevision[0] = unknownOutboundColumns.get(position);
            if (possibleDisplacement) {
                picks.recordDisplacementColumn(x, z);
                player.compensatedEntities.entityPickPositions.invalidateAll();
            }
            if (columnReceipt != null) columnReceipt[0] = picks.columnWritten(x, z, sections != null);
        }, receipt -> {
            pendingColumns.remove(position, pending);
            if (columnReceipt != null) picks.columnConfirmed(columnReceipt[0]);
            if (full
                    && Objects.equals(unknownOutboundColumns.get(position), unknownRevision[0]))
                unknownOutboundColumns.remove(position);
            sectionsToShare.keySet().removeIf(section -> section.position == position
                    && (full || (section.index < sections.length && sections[section.index] != null)));
            if (sections == null) {
                chunks.remove(position);
                blockMotion.removeColumn(x, z);
            } else if (full) {
                blockMotion.removeColumn(x, z);
                chunks.put(position, new Column(x, z, sections, receipt));
            } else {
                Column current = chunks.get(position);
                if (current != null) current.mergeChunks(sections);
            }
        });
    }

    /** Latest server state suitable for a correction, or -1 during unloading or world replacement. */
    public int getServerSentBlockId(int x, int y, int z) {
        long column = chunkPositionToLong(x >> 4, z >> 4);
        if (replacingWorld || unknownOutboundColumns.containsKey(column) || (noNegativeBlocks && y < 0)
                || y < minHeight || y >= maxHeight || !isChunkLoaded(x >> 4, z >> 4)
                || pendingColumns.containsKey(column)) return -1;
        long key = new Vector3i(x, y, z).getSerializedPosition();
        SentBlock sent = sentBlocks.get(key);
        if (sent != null) return sent.stateId;
        BlockPrediction predicted = originalServerBlocks.get(key);
        return predicted == null ? getMovementBlock(x, y, z).getGlobalId() : predicted.getOriginalBlockId();
    }

    public void endSelectionTick() {
        selectionBeforePrediction.clear();
    }

    public void shareStableSections(long now) {
        if (sectionsToShare.isEmpty()) return;
        var iterator = sectionsToShare.entrySet().iterator();
        for (int count = 0; count < 4 && iterator.hasNext(); count++) {
            var entry = iterator.next();
            if (now - entry.getValue() < java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) break;
            DirtySection key = entry.getKey();
            Column column = chunks.get(key.position);
            if (column != null && key.index < column.chunks().length) {
                column.chunks()[key.index] = cc.watchneko.utils.chunks.ChunkSectionPool.shareSection(blockVersion,
                        column.chunks()[key.index]);
            }
            iterator.remove();
        }
    }

    public void beginWorldReplacement() {
        replacingWorld = true;
        unknownOutboundColumns.clear();
        player.placeUseItemPackets.clear();
        player.queuedBreaks.clear();
        sentBlocks.clear();
        pendingColumns.clear();
        endSelectionTick();
        player.movementReceipts.beginWorld();
        player.compensatedEntities.playerPicks.beginWorld();
        player.compensatedEntities.playerPickPositions.beginWorld();
        player.compensatedEntities.interactionPicks.beginWorld();
        player.compensatedEntities.entityPickPositions.beginWorld();
    }

    public boolean isReplacingWorld() {
        return replacingWorld;
    }

    public boolean recordSentWorld(DimensionType dimension, String worldName) {
        DimensionType previousDimension = sentDimension;
        String previousName = sentWorldName;
        sentDimension = dimension;
        sentWorldName = worldName;
        if (previousDimension == null) return false;
        if (blockVersion.isNewerThanOrEquals(ClientVersion.V_1_16) && (previousName != null || worldName != null)) {
            return !Objects.equals(previousName, worldName);
        }
        return dimension.getId(blockVersion) != previousDimension.getId(blockVersion)
                || !Objects.equals(dimension.getName(), previousDimension.getName());
    }

    public void finishWorldReplacement() {
        replacingWorld = false;
        originalServerBlocks.clear();
        serverIsCurrentlyProcessingThesePredictions.clear();
        confirmedPredictionSequence = -1;
        unackedActions.clear();
        currentlyChangedBlocks.clear();
        sectionsToShare.clear();
        blockMotion.clear();
        isCurrentlyPredicting = false;
    }

    public record SentBlock(Vector3i position, int stateId) {}

    private record DirtySection(long position, int index) {}

    public StateType getBlockType(double x, double y, double z) {
        return getBlock((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)).getType();
    }

    public WrappedBlockState getBlock(double x, double y, double z) {
        return getBlock((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
    }

    public double getFluidLevelAt(int x, int y, int z) {
        return Math.max(getWaterFluidLevelAt(x, y, z), getLavaFluidLevelAt(x, y, z));
    }

    public boolean isWaterSourceBlock(int x, int y, int z) {
        WrappedBlockState bukkitBlock = getBlock(x, y, z);
        return Materials.isWaterSource(player.getClientVersion(), bukkitBlock);
    }

    public boolean containsLiquid(SimpleCollisionBox var0) {
        return Collisions.hasMaterial(player, var0, data -> Materials.isWater(player.getClientVersion(), data.first()) || data.first().getType() == StateTypes.LAVA);
    }

    public double getLavaFluidLevelAt(int x, int y, int z) {
        WrappedBlockState magicBlockState = getBlock(x, y, z);
        WrappedBlockState magicBlockStateAbove = getBlock(x, y + 1, z);

        if (magicBlockState.getType() != StateTypes.LAVA) return 0;
        if (magicBlockStateAbove.getType() == StateTypes.LAVA) return 1;

        int level = magicBlockState.getLevel();

        // If it is lava or flowing lava
        if (level >= 8) {
            // Falling lava has a level of 8
            return 8 / 9f;
        }

        return (8 - level) / 9f;
    }

    public boolean containsLava(SimpleCollisionBox var0) {
        return Collisions.hasMaterial(player, var0, data -> data.first().getType() == StateTypes.LAVA);
    }

    public double getWaterFluidLevelAt(double x, double y, double z) {
        return getWaterFluidLevelAt(GrimMath.floor(x), GrimMath.floor(y), GrimMath.floor(z));
    }

    public double getWaterFluidLevelAt(int x, int y, int z) {
        WrappedBlockState wrappedBlock = getBlock(x, y, z);
        boolean isWater = Materials.isWater(player.getClientVersion(), wrappedBlock);

        if (!isWater) return 0;

        // If water has water above it, it's block height is 1, even if it's waterlogged
        if (Materials.isWater(player.getClientVersion(), getBlock(x, y + 1, z))) {
            return 1;
        }

        // If it is water or flowing water
        if (wrappedBlock.getType() == StateTypes.WATER) {
            int level = wrappedBlock.getLevel();

            // Falling water has a level of 8
            if ((level & 0x8) == 8) return 8 / 9f;

            return (8 - level) / 9f;
        }

        // The block is water, isn't water material directly, and doesn't have block above, so it is waterlogged
        // or another source-like block such as kelp.
        return 8 / 9F;
    }

    public void removeChunkLater(int chunkX, int chunkZ) {
        long chunkPosition = chunkPositionToLong(chunkX, chunkZ);
        player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), () -> chunks.remove(chunkPosition));
    }

    public void setDimension(DimensionType dimension, User user) {
        // No world height NBT
        if (PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_17))
            return;

        minHeight = dimension.getMinY();
        maxHeight = minHeight + dimension.getHeight();
    }

    public WrappedBlockState getBlock(Vector3dm aboveCCWPos) {
        return getBlock(aboveCCWPos.getX(), aboveCCWPos.getY(), aboveCCWPos.getZ());
    }
}
