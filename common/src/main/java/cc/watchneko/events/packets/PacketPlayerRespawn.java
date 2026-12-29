package cc.watchneko.events.packets;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.impl.badpackets.BadPacketsE;
import cc.watchneko.checks.impl.badpackets.BadPacketsF;
import cc.watchneko.checks.impl.badpackets.BadPacketsG;
import cc.watchneko.checks.impl.badpackets.BadPacketsH;
import cc.watchneko.checks.impl.badpackets.BadPacketsM;
import cc.watchneko.checks.impl.combat.EntityActionProcessor;
import cc.watchneko.checks.impl.breaking.FastBreak;
import cc.watchneko.checks.impl.elytra.ElytraC;
import cc.watchneko.checks.impl.interact.BlockRayCast;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.data.KnownInput;
import cc.watchneko.utils.data.TrackerData;
import cc.watchneko.utils.data.packetentity.PacketEntitySelf;
import cc.watchneko.utils.enums.Pose;
import cc.watchneko.utils.math.Vector3dm;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerJoinGame;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerRespawn;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateHealth;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * PlayerRespawnS2CPacket info (1.20.2+):
 * If the world is different (check via registry key), world is recreated (all entities etc destroyed).
 * <p>
 * Client player is ALWAYS recreated
 * <p>
 * If the packet has the `KEEP_TRACKED_DATA` flag:
 * Sneaking and Sprinting fields are kept on the new client player.
 * <p>
 * If the packet has the `KEEP_ATTRIBUTES` flag:
 * Attributes are kept.
 * <p>
 * New client player is initialised:
 * Pose is set to standing.
 * Velocity is set to zero.
 * Pitch is set to 0.
 * Yaw is set to -180.
 */
// TODO update for 1.20.2-
public class PacketPlayerRespawn extends PacketListenerAbstract {

    private static final byte KEEP_ATTRIBUTES = 1;
    private static final byte KEEP_TRACKED_DATA = 2;
    private static final byte KEEP_ALL = 3;

    public PacketPlayerRespawn() {
        super(PacketListenerPriority.MONITOR);
    }

    private boolean hasFlag(WrapperPlayServerRespawn respawn, byte flag) {
        // This packet was added in 1.16
        if (flag == KEEP_ATTRIBUTES) {
            // On versions older than 1.15, via does not keep all attributes.
            // https://github.com/ViaVersion/ViaVersion/blob/master/common/src/main/java/com/viaversion/viaversion/protocols/v1_15_2to1_16/rewriter/EntityPacketRewriter1_16.java#L124
            if (PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_15)) {
                return false;
            }
        } else if (flag == KEEP_TRACKED_DATA) {
            // But for metadata, via DOES keep all data
            if (PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_15)) {
                return true;
            }
        }

        return (respawn.getKeptData() & flag) != 0;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled()) return;

        if (event.getPacketType() == PacketType.Play.Server.UPDATE_HEALTH) {
            WrapperPlayServerUpdateHealth health = new WrapperPlayServerUpdateHealth(event);

            PlayerData player = WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());
            if (player == null) return;

            player.resetRespawnTick();
            //
            if (player.packetStateData.lastFood == health.getFood()
                    && player.packetStateData.lastHealth == health.getHealth()
                    && player.packetStateData.lastSaturation == health.getFoodSaturation()
                    && PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_9))
                return;

            player.packetStateData.lastFood = health.getFood();
            player.packetStateData.lastHealth = health.getHealth();
            player.packetStateData.lastSaturation = health.getFoodSaturation();

            player.sendTransaction();

            if (health.getFood() == 20) { // Split so transaction before packet
                player.latencyUtils.addRealTimeTask(player.lastTransactionReceived.get(), () -> player.food = 20);
            } else { // Split so transaction after packet
                player.latencyUtils.addRealTimeTask(player.lastTransactionReceived.get() + 1, () -> player.food = health.getFood());
            }

            if (health.getHealth() <= 0) {
                player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), () -> {
                    player.compensatedEntities.self.isDead = true;
                    player.checkManager.getPacketCheck(BadPacketsM.class).onDeath();
                });
            } else {
                player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get() + 1, () -> player.compensatedEntities.self.isDead = false);
            }

            event.getTasksAfterSend().add(player::sendTransaction);
        }

        if (event.getPacketType() == PacketType.Play.Server.JOIN_GAME) {
            PlayerData player = WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());
            if (player == null) return;

            WrapperPlayServerJoinGame joinGame = new WrapperPlayServerJoinGame(event);
            player.gamemode = joinGame.getGameMode();
            player.entityID = joinGame.getEntityId();
            player.dimensionType = joinGame.getDimensionType();
            player.worldName = joinGame.getWorldName();
            if (player.movementSimulation.isUnified()) {
                player.compensatedWorld.recordSentWorld(joinGame.getDimensionType(), joinGame.getWorldName());
            }

            if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_15)
                    && event.getServerVersion().isNewerThanOrEquals(ServerVersion.V_1_15)) {
                player.packetStateData.showsDeathScreen = joinGame.isRespawnScreenEnabled();
            }

            if (PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_17))
                return;
            player.compensatedWorld.setDimension(joinGame.getDimensionType(), event.getUser());
        }

        if (event.getPacketType() == PacketType.Play.Server.RESPAWN) {
            WrapperPlayServerRespawn respawn = new WrapperPlayServerRespawn(event);

            PlayerData player = WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());
            if (player == null) return;

            boolean unified = player.movementSimulation.isUnified();
            boolean sentWorldChanged = unified && player.compensatedWorld.recordSentWorld(
                    respawn.getDimensionType(), respawn.getWorldName().orElse(null));
            if (!unified) event.getTasksAfterSend().add(player::sendTransaction);

            // Force the player to accept a teleport before respawning
            // (We won't process movements until they accept a teleport, we won't let movements though either)
            // Also invalidate previous positions
            player.getSetbackTeleportUtil().hasAcceptedSpawnTeleport = false;
            player.getSetbackTeleportUtil().lastKnownGoodPosition = null;

            // Outbound replication reads this state while subsequent packets are encoded.
            if (sentWorldChanged || (!unified && isWorldChange(player, respawn))) {
                player.compensatedEntities.serverPositionsMap.clear();
            }
            if (unified) {
                player.compensatedEntities.serverPlayerVehicle = null;
                player.compensatedEntities.selfTrackedEntity = new TrackerData(0, 0, 0, 0, 0, EntityTypes.PLAYER, player.lastTransactionSent.get());
            }

            Consumer<Boolean> resetOnReceipt = changedWorld -> {
                // From 1.16 to 1.19, this doesn't get set to false for whatever reason
                if (player.getClientVersion().isOlderThan(ClientVersion.V_1_16) || player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_20)) {
                    player.isSneaking = false;
                }

                player.lastOnGround = false;
                player.clientClaimsLastOnGround = false;
                player.onGround = false;
                player.isInBed = false;
                player.packetStateData.setSlowedByUsingItem(false);
                player.packetStateData.packetPlayerOnGround = false; // If somewhere else pulls last ground to fix other issues
                player.packetStateData.lastClaimedPosition = new Vector3d();
                player.filterMojangStupidityOnMojangStupidity = new Vector3d();

                final boolean keepTrackedData = this.hasFlag(respawn, KEEP_TRACKED_DATA);

                if (!keepTrackedData) {
                    player.powderSnowFrozenTicks = 0;
                    player.compensatedEntities.self.hasGravity = true;
                    player.playerEntityHasGravity = true;
                    player.packetStateData.knownInput = KnownInput.DEFAULT;
                    player.checkManager.getPostPredictionCheck(ElytraC.class).exempt = true;

                    // 1.19.4 uses current sprinting, older versions use last sprinting
                    if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_19_4)) {
                        player.isSprinting = false;
                    } else {
                        player.lastSprintingForSpeed = false;
                    }
                } else if (player.vehicleData.lastDummy) {
                    player.isSprinting = player.lastSprinting;
                    if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_5)) {
                        player.uncertaintyHandler.sprintAttributeDesynced = true;
                        player.uncertaintyHandler.sprintAttributeCanRefresh = false;
                        player.uncertaintyHandler.sprintRefreshProbeTicks = 0;
                    }
                }

                player.checkManager.getPacketCheck(BadPacketsE.class).handleRespawn(); // Reminder ticks reset
                player.checkManager.getPacketCheck(BadPacketsG.class).handleRespawn();
                player.checkManager.getPacketCheck(BadPacketsM.class).handleRespawn();
                player.checkManager.getCheck(FastBreak.class).resetDestroyDelay();
                player.packetStateData.pendingRaycast = false;
                player.checkManager.getPacketCheck(EntityActionProcessor.class).clearRaycasts();
                player.checkManager.getBlockPlaceCheck(BlockRayCast.class).onWorldChange();
                player.placeUseItemPackets.clear();
                player.queuedBreaks.clear();
                // compensate for immediate respawn gamerule
                if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_15)) {
                    player.checkManager.getPacketCheck(BadPacketsF.class).exemptNext = true;
                }

                // EVERYTHING gets reset on a cross dimensional teleport, clear chunks and entities!
                if (changedWorld) {
                    player.compensatedEntities.entityMap.clear();
                    player.compensatedWorld.activePistons.clear();
                    player.compensatedWorld.openShulkerBoxes.clear();
                    player.compensatedWorld.chunks.clear();
                    if (unified) player.compensatedWorld.finishWorldReplacement();
                    player.compensatedWorld.isRaining = false;
                    player.checkManager.getBlockPlaceCheck(BadPacketsH.class).onWorldChange();
                }
                player.dimensionType = respawn.getDimensionType();
                player.worldName = respawn.getWorldName().orElse(null);

                if (unified) {
                    player.compensatedEntities.self.eject();
                } else {
                    player.compensatedEntities.serverPlayerVehicle = null;
                    player.compensatedEntities.selfTrackedEntity = new TrackerData(0, 0, 0, 0, 0, EntityTypes.PLAYER, player.lastTransactionSent.get());
                }
                player.compensatedEntities.self = new PacketEntitySelf(player, player.compensatedEntities.self);
                player.cameraEntity.reset();

                if (player.getClientVersion().isOlderThan(ClientVersion.V_1_14)) { // 1.14+ players send a packet for this, listen for it instead
                    player.isSprinting = false;
                    player.checkManager.getPacketCheck(BadPacketsF.class).lastSprinting = false; // Pre 1.14 clients set this to false when creating new entity
                    // TODO: What the fuck viaversion, why do you throw out keep all metadata?
                    // The server doesn't even use it... what do we do?
                    player.compensatedEntities.hasSprintingAttributeEnabled = false;
                }
                player.pose = Pose.STANDING;
                player.clientVelocity = new Vector3dm();
                player.gamemode = respawn.getGameMode();
                if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_17)) {
                    player.compensatedWorld.setDimension(respawn.getDimensionType(), event.getUser());
                }

                if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_16) && !this.hasFlag(respawn, KEEP_ATTRIBUTES)) {
                    // Reset attributes if not kept
                    player.compensatedEntities.self.resetAttributes();
                    player.compensatedEntities.hasSprintingAttributeEnabled = false;
                    player.uncertaintyHandler.sprintAttributeDesynced = player.isSprinting;
                    player.uncertaintyHandler.sprintAttributeCanRefresh = false;
                    player.uncertaintyHandler.sprintRefreshProbeTicks = 0;
                }
            };
            if (unified) {
                event.getTasksAfterSend().add(() -> {
                    if (event.isCancelled()) return;
                    if (sentWorldChanged) {
                        player.compensatedWorld.beginWorldReplacement();
                    }
                    player.movementReceipts.packetWritten(() -> {}, receipt -> resetOnReceipt.accept(sentWorldChanged));
                });
            } else {
                player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get() + 1,
                        () -> resetOnReceipt.accept(isWorldChange(player, respawn)));
            }
        }
    }

    private boolean isWorldChange(PlayerData player, WrapperPlayServerRespawn respawn) {
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_16) && PacketEvents.getAPI().getServerManager().getVersion().isNewerThan(ServerVersion.V_1_16)) {
            return !Objects.equals(respawn.getWorldName().orElse(null), player.worldName);
        }

        ClientVersion version = PacketEvents.getAPI().getServerManager().getVersion().toClientVersion();
        return respawn.getDimensionType().getId(version) != player.dimensionType.getId(version)
                || !Objects.equals(respawn.getDimensionType().getName(), player.dimensionType.getName());
    }
}
