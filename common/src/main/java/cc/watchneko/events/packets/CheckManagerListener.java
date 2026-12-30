package cc.watchneko.events.packets;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.impl.analysis.AnalysisA;
import cc.watchneko.checks.impl.autoclicker.AutoclickerD;
import cc.watchneko.checks.impl.breaking.FastBreak;
import cc.watchneko.checks.impl.breaking.FastBreakB;
import cc.watchneko.checks.impl.combat.EntityActionProcessor;
import cc.watchneko.checks.impl.interact.BlockRayCast;
import cc.watchneko.checks.impl.packetorder.PacketOrderP;
import cc.watchneko.checks.impl.scaffolding.ScaffoldProcessor;
import cc.watchneko.cloud.RecordingSessions;
import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementCollisionSolver;
import cc.watchneko.predictionengine.MovementCollisionSolver.GroundContact;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.anticheat.update.*;
import cc.watchneko.utils.blockplace.BlockPlaceResult;
import cc.watchneko.utils.blockplace.ConsumesBlockPlace;
import cc.watchneko.utils.change.BlockModification;
import cc.watchneko.utils.data.*;
import cc.watchneko.utils.inventory.Inventory;
import cc.watchneko.utils.latency.CompensatedWorld;
import cc.watchneko.utils.latency.PlayerPickPositions;
import cc.watchneko.utils.math.VectorUtils;
import cc.watchneko.utils.nmsutil.*;
import cc.watchneko.utils.nmsutil.raycast.Raycast;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext.Turn;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemType;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.Location;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.defaulttags.BlockTags;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.protocol.world.states.type.StateValue;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3f;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.*;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerAcknowledgeBlockChanges;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetSlot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

public class CheckManagerListener extends PacketListenerAbstract {

    // 26.3+ puts the position into the teleport confirmation packet instead of sending a separate C03
    private static final boolean TELEPORT_CONTAINS_POSITION = PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_26_3);

    // Manual filter on FINISH_DIGGING to prevent clients setting non-breakable blocks to air
    private static final Function<StateType, Boolean> BREAKABLE = type -> !type.isAir() && type.getHardness() != -1.0f && type != StateTypes.WATER && type != StateTypes.LAVA;

    public CheckManagerListener() {
        super(PacketListenerPriority.LOW);
    }

    private static Vector3f placementCursor(PlayerData player, WrapperPlayClientPlayerBlockPlacement packet) {
        Vector3f cursor = packet.getCursorPosition();
        if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_11)
                && player.getClientVersion().isOlderThan(ClientVersion.V_1_11)
                && cursor.getX() * 15 % 1 == 0 && cursor.getY() * 15 % 1 == 0 && cursor.getZ() * 15 % 1 == 0) {
            return new Vector3f((int) (cursor.getX() * 15) / 16f, (int) (cursor.getY() * 15) / 16f, (int) (cursor.getZ() * 15) / 16f);
        }
        return cursor;
    }

    private static void pourBucket(PlayerData player, ItemStack held, StateType toPlace, InteractionHand hand, int sequence, Raycast.BlockHitResult result) {
        HitData data = result.hit();
        if (data != null) {
            BlockPlace blockPlace = new BlockPlace(player, hand, data.position(), data.closestDirection().getFaceValue(), data.closestDirection(), held, result, sequence);
            if (!checkUseItemRayCast(player, blockPlace)) return;

            boolean didPlace = false;

            // Powder snow, lava, and water all behave like placing normal blocks after checking for waterlogging (replace clicked always false though)
            // If we hit a waterloggable block, then the bucket is directly placed
            // Otherwise, use the face to determine where to place the bucket
            if (Materials.isPlaceableWaterBucket(blockPlace.itemStack.getType()) && PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_13)) {
                blockPlace.replaceClicked = true; // See what's in the existing place
                WrappedBlockState existing = blockPlace.getExistingBlockData();
                if (!(boolean) existing.getInternalData().getOrDefault(StateValue.WATERLOGGED, true)) {
                    // Strangely, the client does not predict waterlogged placements
                    didPlace = true;
                }
            }

            if (!didPlace) {
                blockPlace.replaceClicked = false;
                if (toPlace == StateTypes.WATER && player.dimensionType != null && player.dimensionType.isUltraWarm()) {
                    if (!player.compensatedWorld.withCurrentBlockRead(read ->
                            blockPlace.getExistingBlockData().getType().isAir() && read.getFailure() == null)) return;
                } else if (!blockPlace.set(toPlace)) return;
            }

            if (player.gamemode != GameMode.CREATIVE) {
                player.inventory.markSlotAsResyncing(blockPlace);
                if (hand == InteractionHand.MAIN_HAND) {
                    player.inventory.inventory.setHeldItem(ItemStack.builder().type(ItemTypes.BUCKET).amount(1).build());
                } else {
                    player.inventory.inventory.setPlayerInventoryItem(Inventory.SLOT_OFFHAND, ItemStack.builder().type(ItemTypes.BUCKET).amount(1).build());
                }
            }
        }
    }

    public static void handleQueuedPlaces(PlayerData player) {
        handleQueuedPlaces(player, null);
    }

    private static void handleQueuedPlaces(PlayerData player, Turn turn) {
        // Handle queue'd block places
        BlockPlaceSnapshot snapshot;
        while ((snapshot = player.placeUseItemPackets.poll()) != null) {
            double lastX = player.x;
            double lastY = player.y;
            double lastZ = player.z;
            float lastYaw = player.xRot;
            float lastPitch = player.yRot;
            boolean lastSneaking = player.isSneaking;

            player.x = player.packetStateData.lastClaimedPosition.getX();
            player.y = player.packetStateData.lastClaimedPosition.getY();
            player.z = player.packetStateData.lastClaimedPosition.getZ();
            player.isSneaking = snapshot.sneaking();

            if (player.inVehicle()) {
                Vector3d posFromVehicle = BoundingBoxSize.getRidingOffsetFromVehicle(player.compensatedEntities.self.getRiding(), player);
                player.x = posFromVehicle.getX();
                player.y = posFromVehicle.getY();
                player.z = posFromVehicle.getZ();
            }

            if (turn != null) {
                player.xRot = turn.look().yaw();
                player.yRot = turn.look().pitch();
            }

            player.compensatedWorld.startPredicting();
            try {
                handleBlockPlaceOrUseItem(snapshot, player, turn);
            } finally {
                player.x = lastX;
                player.y = lastY;
                player.z = lastZ;
                player.xRot = lastYaw;
                player.yRot = lastPitch;
                player.isSneaking = lastSneaking;
                player.compensatedWorld.stopPredicting(snapshot.sequence());
            }
        }
    }

    public static void handleQueuedBreaks(PlayerData player) {
        handleQueuedBreaks(player, null);
    }

    private static void handleQueuedBreaks(PlayerData player, Turn turn) {
        BlockBreak blockBreak;
        while ((blockBreak = player.queuedBreaks.poll()) != null) {
            var evidence = blockBreak.raycastEvidence;
            if (evidence == null) continue;
            var result = evidence.resolve(turn);
            if (blockBreak.instantPrediction && result.definiteMatch()) predictInstantBreak(player, blockBreak);
        }
    }

    private static BlockPlaceSnapshot captureUseItem(PlayerData player, InteractionHand hand, int sequence) {
        var held = player.inventory.getItemInHand(hand);
        var type = held.getType();
        var profile = type == ItemTypes.LILY_PAD ? Raycast.PickProfile.LILY_PAD
                : type == ItemTypes.BUCKET ? Raycast.PickProfile.FILL_BUCKET
                : Materials.transformBucketMaterial(type) != null ? Raycast.PickProfile.POUR_BUCKET : null;
        var pick = profile == null ? null : Raycast.pickBlock(player, profile, hand, profile == Raycast.PickProfile.POUR_BUCKET
                ? StateTypes.AIR : type.getPlacedType(), null, null);
        if (pick != null && player.checkManager.getBlockPlaceCheck(BlockRayCast.class).isDebug()) Raycast.log(pick.evidence());
        return new BlockPlaceSnapshot(hand, sequence, player.isSneaking, held, false,
                player.packetStateData.lastSlotSelected, pick, null);
    }

    private static void queuePlace(PlayerData player, PacketReceiveEvent event, BlockPlaceSnapshot snapshot) {
        event.getPostTasks().add(() -> {
            if (!event.isCancelled() && !player.compensatedWorld.isReplacingWorld()) player.placeUseItemPackets.add(snapshot);
        });
    }

    private static void handleUseItem(PlayerData player, BlockPlaceSnapshot snapshot, InteractionHand hand, int sequence,
                                      Raycast.BlockHitResult pick) {
        if (pick == null || !pick.known() || !player.compensatedWorld.canPredictSequence(sequence)
                || player.gamemode == GameMode.SPECTATOR || player.gamemode == GameMode.ADVENTURE) return;
        // The queued prediction must still refer to the same hand and owner before it applies side effects.
        var held = snapshot.item();
        if (hand == InteractionHand.MAIN_HAND && snapshot.slot() != player.packetStateData.lastSlotSelected
                || !held.equals(player.inventory.getItemInHand(hand))
                || !player.compensatedWorld.withCurrentBlockRead(read -> {
                    int state = player.compensatedWorld.getBlock(pick.block().position()).getGlobalId();
                    return read.getFailure() == null && state == pick.block().stateId();
                })) return;
        if (held.getType() == ItemTypes.LILY_PAD) {
            placeLilypad(player, hand, sequence, pick);
        } else if (held.getType() == ItemTypes.BUCKET) {
            placeBucket(player, hand, sequence, pick);
        } else {
            pourBucket(player, held, Materials.transformBucketMaterial(held.getType()), hand, sequence, pick);
        }
    }

    private static void handleBlockPlaceOrUseItem(BlockPlaceSnapshot snapshot, PlayerData player, Turn turn) {
        var picked = snapshot.pick() == null ? null : snapshot.pick().resolve(turn);
        var click = snapshot.click();
        if (click == null) {
            handleUseItem(player, snapshot, snapshot.hand(), snapshot.sequence(), picked);
            return;
        }

        ItemStack placedWith = snapshot.item();
        BlockPlace blockPlace = new BlockPlace(player, snapshot.hand(), click.position(), click.faceId(),
                click.face(), placedWith, picked, snapshot.sequence(), click.cursor());
        blockPlace.isInside = click.inside();
        if (!player.compensatedWorld.canPredictSequence(snapshot.sequence()) || !blockPlace.hasPlacementPosition()
                || blockPlace.clickedStateId != click.stateId()
                || snapshot.hand() == InteractionHand.MAIN_HAND && snapshot.slot() != player.packetStateData.lastSlotSelected
                || !placedWith.equals(player.inventory.getItemInHand(snapshot.hand()))) return;

        boolean matchesClick = picked.block() != null && picked.block().position().equals(click.position())
                && picked.block().stateId() == blockPlace.clickedStateId;
        // An incomplete ray read cannot disprove the packet's click; keep placement prediction and other checks running.
        if (!matchesClick && (picked.decision().definiteMatch() || picked.decision().definiteFailure())) return;

        if ((!player.isSneaking || snapshot.emptyHands()) && snapshot.hand() == InteractionHand.MAIN_HAND) {
            StateType placedAgainst = blockPlace.getPlacedAgainstMaterial();
            if (player.getClientVersion().isOlderThan(ClientVersion.V_1_11) && (placedAgainst == StateTypes.IRON_TRAPDOOR
                    || placedAgainst == StateTypes.IRON_DOOR || BlockTags.FENCES.contains(placedAgainst))
                    || player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8) && BlockTags.CAULDRONS.contains(placedAgainst)
                    || Materials.isClientSideInteractable(placedAgainst)) {
                Vector3i location = blockPlace.position;
                player.compensatedWorld.tickOpenable(location.x, location.y, location.z);
                return;
            }
            if (ConsumesBlockPlace.consumesPlace(player, player.compensatedWorld.getBlock(blockPlace.position), blockPlace)) {
                return;
            }
        }
        if (player.gamemode == GameMode.SPECTATOR || player.gamemode == GameMode.ADVENTURE) return;

        if (placedWith.getType().getPlacedType() != null || placedWith.getType() == ItemTypes.FLINT_AND_STEEL
                || placedWith.getType() == ItemTypes.FIRE_CHARGE) {
            BlockPlaceResult.getMaterialData(placedWith.getType()).applyBlockPlaceToWorld(player, blockPlace);
        }
    }

    private static void placeBucket(PlayerData player, InteractionHand hand, int sequence, Raycast.BlockHitResult result) {
        HitData data = result.hit();

        if (data != null) {
            BlockPlace blockPlace = new BlockPlace(player, hand, data.position(), data.closestDirection().getFaceValue(), data.closestDirection(), ItemStack.EMPTY, result, sequence);
            blockPlace.replaceClicked = true; // Replace the block clicked, not the block in the direction
            if (!checkUseItemRayCast(player, blockPlace)) return;

            var state = data.state();
            ItemType type;
            boolean changed;
            if (state.getType() == StateTypes.POWDER_SNOW) {
                type = ItemTypes.POWDER_SNOW_BUCKET;
                changed = blockPlace.set(StateTypes.AIR);
            } else if ((state.getType() == StateTypes.LAVA || state.getType() == StateTypes.WATER) && state.getLevel() == 0) {
                type = state.getType() == StateTypes.LAVA ? ItemTypes.LAVA_BUCKET : ItemTypes.WATER_BUCKET;
                changed = blockPlace.set(StateTypes.AIR);
            } else if (Materials.isWaterlogged(result.evidence().context().profile().client(), state)) {
                type = ItemTypes.WATER_BUCKET;
                state.setWaterlogged(false);
                changed = blockPlace.set(state);
            } else return;

            if (changed && player.gamemode != GameMode.CREATIVE) {
                player.inventory.markSlotAsResyncing(blockPlace);
                setPlayerItem(player, hand, type);
            }
        }
    }

    public static void setPlayerItem(PlayerData player, InteractionHand hand, ItemType type) {
        // Give the player a water bucket
        if (player.gamemode != GameMode.CREATIVE) {
            if (hand == InteractionHand.MAIN_HAND) {
                if (player.inventory.getHeldItem().getAmount() == 1) {
                    player.inventory.inventory.setHeldItem(ItemStack.builder().type(type).amount(1).build());
                } else { // Give the player a water bucket
                    player.inventory.inventory.add(ItemStack.builder().type(type).amount(1).build());
                    // and reduce the held item
                    player.inventory.getHeldItem().setAmount(player.inventory.getHeldItem().getAmount() - 1);
                }
            } else {
                if (player.inventory.getOffHand().getAmount() == 1) {
                    player.inventory.inventory.setPlayerInventoryItem(Inventory.SLOT_OFFHAND, ItemStack.builder().type(type).amount(1).build());
                } else { // Give the player a water bucket
                    player.inventory.inventory.add(Inventory.SLOT_OFFHAND, ItemStack.builder().type(type).amount(1).build());
                    // and reduce the held item
                    player.inventory.getOffHand().setAmount(player.inventory.getOffHand().getAmount() - 1);
                }
            }
        }
    }

    private static void placeLilypad(PlayerData player, InteractionHand hand, int sequence, Raycast.BlockHitResult result) {
        HitData data = result.hit();

        if (data != null) {
            var pos = data.position().add(0, 1, 0);
            if (!player.compensatedWorld.withCurrentBlockRead(read ->
                    player.compensatedWorld.getBlock(pos).getType().isAir() && read.getFailure() == null)) return;

            BlockPlace blockPlace = new BlockPlace(player, hand, data.position(), data.closestDirection().getFaceValue(), data.closestDirection(), ItemStack.EMPTY, result, sequence);
            blockPlace.replaceClicked = false; // Not possible with use item
            if (!checkUseItemRayCast(player, blockPlace)) return;

            // We checked for a full fluid block below here.
            if (Materials.isWater(result.evidence().context().profile().client(), data.state())
                    || data.state().getType() == StateTypes.ICE || data.state().getType() == StateTypes.FROSTED_ICE) {
                if (blockPlace.set(pos, StateTypes.LILY_PAD.createBlockState(CompensatedWorld.blockVersion))
                        && player.gamemode != GameMode.CREATIVE) {
                    player.inventory.markSlotAsResyncing(blockPlace);
                    if (hand == InteractionHand.MAIN_HAND) {
                        player.inventory.inventory.getHeldItem().setAmount(player.inventory.inventory.getHeldItem().getAmount() - 1);
                    } else {
                        player.inventory.getOffHand().setAmount(player.inventory.getOffHand().getAmount() - 1);
                    }
                }
            }
        }
    }

    private static boolean checkUseItemRayCast(PlayerData player, BlockPlace blockPlace) {
        player.checkManager.getBlockPlaceCheck(BlockRayCast.class).onBlockPlace(blockPlace);
        return !blockPlace.isCancelled();
    }

    private static boolean isMojangStupid(PlayerData player, PacketReceiveEvent event, WrapperPlayClientPlayerFlying flying) {
        // Teleports are not stupidity packets.
        if (player.packetStateData.lastPacketWasTeleport) return false;
        // Mojang has become less stupid!
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21)) return false;

        final Location location = flying.getLocation();
        final double threshold = player.getMovementThreshold();

        // Don't check duplicate 1.17 packets (Why would you do this mojang?)
        // Don't check rotation since it changes between these packets, with the second being irrelevant.
        //
        // removed a large rant, but I'm keeping this out of context insult below
        // EVEN A BUNCH OF MONKEYS ON A TYPEWRITER COULDNT WRITE WORSE NETCODE THAN MOJANG
        if (!player.packetStateData.lastPacketWasTeleport && flying.hasPositionChanged() && flying.hasRotationChanged() &&
                // Ground status will never change in this stupidity packet
                ((flying.isOnGround() == player.packetStateData.packetPlayerOnGround
                        // Mojang added this stupid mechanic in 1.17
                        && (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_17) &&
                        // Due to 0.03, we can't check exact position, only within 0.03
                        player.filterMojangStupidityOnMojangStupidity.distanceSquared(location.getPosition()) < threshold * threshold))
                        // If the player was in a vehicle, has position and look, and wasn't a teleport, then it was this stupid packet
                        || player.inVehicle())) {

            // Mark that we want this packet to be cancelled from reaching the server
            // Additionally, only yaw/pitch matters: https://github.com/GrimAnticheat/Grim/issues/1275#issuecomment-1872444018
            // 1.9+ isn't impacted by this packet as much.
            if (PacketEvents.getAPI().getServerManager().getVersion().isOlderThanOrEquals(ServerVersion.V_1_9)) {
                if (player.isCancelDuplicatePacket()) {
                    player.packetStateData.cancelDuplicatePacket = true;
                }
            } else {
                // Override location to force it to use the last real position of the player. Prevents position-related bypasses like nofall.
                flying.setLocation(new Location(player.filterMojangStupidityOnMojangStupidity.getX(), player.filterMojangStupidityOnMojangStupidity.getY(), player.filterMojangStupidityOnMojangStupidity.getZ(), location.getYaw(), location.getPitch()));
                event.markForReEncode(true);
            }

            player.packetStateData.lastPacketWasOnePointSeventeenDuplicate = true;

            if (!player.isIgnoreDuplicatePacketRotation()) {
                if (player.xRot != location.getYaw() || player.yRot != location.getPitch()) {
                    player.lastXRot = player.xRot;
                    player.lastYRot = player.yRot;
                }

                // Take the pitch and yaw, just in case we were wrong about this being a stupidity packet
                player.xRot = location.getYaw();
                player.yRot = location.getPitch();
            }

            player.packetStateData.lastClaimedPosition = location.getPosition();
            return true;
        }
        return false;
    }

    /**
     * Whether this packet claims a position meaningfully different from the one the server holds.
     *
     * <p>The tolerance matches the reference implementation's {@code distance > 1e-4} check. It filters
     * the float-noise packets some clients send on a stationary tick, which would otherwise look like
     * movement with no rotation.
     */
    private static boolean positionMoved(PlayerData player, double x, double y, double z) {
        final double dx = x - player.x;
        final double dy = y - player.y;
        final double dz = z - player.z;
        return dx * dx + dy * dy + dz * dz > 1e-8;
    }

    private static void handleFlying(PlayerData player, double x, double y, double z, float yaw, float pitch, boolean hasPosition, boolean hasLook, boolean onGround, TeleportAcceptData teleportData, PacketReceiveEvent event) {
        if (!hasPosition) {
            // This may need to be secured later, although nothing that is very important relies on this
            // 1.8 ghost clients can't abuse this anyway
            player.uncertaintyHandler.lastPointThree.reset();
        }

        // We can't set the look if this is actually the stupidity packet
        // If the last packet wasn't stupid, then ignore this logic
        // If it was stupid, only change the look if it's different
        // Otherwise, reach and fireworks can false
        if (hasLook && (!player.packetStateData.lastPacketWasOnePointSeventeenDuplicate ||
                player.xRot != yaw || player.yRot != pitch)) {
            player.lastXRot = player.xRot;
            player.lastYRot = player.yRot;
        }

        if (player.packetStateData.lastPacketWasTeleport || player.packetStateData.lastPacketWasOnePointSeventeenDuplicate) {
            discardLookBoundary(player);
        } else if (player.packetStateData.pendingRaycast) {
            finishRaycasts(player, Turn.fromMovement(player, hasLook, yaw, pitch));
        }

        // We can set the new pos after the places
        if (hasPosition) {
            player.packetStateData.lastClaimedPosition = new Vector3d(x, y, z);
        }

        boolean unified = player.movementSimulation.isUnified();
        player.movementSimulation.setSupportedLanding(false);
        if (unified && !hasPosition && onGround && !player.inVehicle()) {
            player.packetStateData.groundContactBeforeTick = player.getSetbackTeleportUtil().insideUnloadedChunk()
                    ? GroundContact.UNKNOWN : MovementCollisionSolver.groundNearPosition(player, player.x, player.y, player.z);
        }

        // This stupid mechanic has been measured with 0.03403409022229198 y velocity... DAMN IT MOJANG, use 0.06 to be safe...
        if (!hasPosition && onGround != player.packetStateData.packetPlayerOnGround && !player.inVehicle()) {
            // Check for blocks within 0.03 of the player's position before allowing ground to be true - if 0.03
            // Cannot use collisions like normal because stepping messes it up :(
            //
            // This may need to be secured better, but limiting the new setback positions seems good enough for now...
            GroundContact support;
            if (unified) {
                support = onGround ? player.packetStateData.groundContactBeforeTick : GroundContact.SUPPORTED;
            } else {
                // 0.03更新情况下怎么发的onGround false?
                // 这个修复我不知道是否能使用于1.18.2前的版本 没测试过
                final boolean canFeasiblyPointThree = (onGround || player.isPointThree())
                        && Collisions.slowCouldPointThreeHitGround(player, player.x, player.y, player.z);
                boolean nearSupport = player.compensatedWorld.isNearHardEntity(player.boundingBox.copy().expand(4));
                support = !canFeasiblyPointThree && !nearSupport ? GroundContact.UNSUPPORTED : GroundContact.SUPPORTED;
            }
            boolean rising = player.clientVelocity.getY() > 0.06 && !player.uncertaintyHandler.wasAffectedByStuckSpeed();
            if (support == GroundContact.UNSUPPORTED || (!unified || onGround) && rising && support != GroundContact.UNKNOWN) {
                // Ghost block/0.03 abuse
                player.getSetbackTeleportUtil().executeForceResync();;
                onGround = false;
            } else {
                // Accept the new ground status
                if (support == GroundContact.SUPPORTED) {
                    player.lastOnGround = onGround;
                    player.clientClaimsLastOnGround = onGround;
                    if (unified && onGround) player.movementSimulation.setSupportedLanding(true);
                }
                player.uncertaintyHandler.onGroundUncertain = true;
            }
        }

        if (!player.packetStateData.lastPacketWasTeleport) {
            player.packetStateData.packetPlayerOnGround = onGround;
        }

        if (hasLook) {
            player.xRot = yaw;
            player.yRot = pitch;

            float deltaXRot = player.xRot - player.lastXRot;
            float deltaYRot = player.yRot - player.lastYRot;

            final RotationUpdate update = new RotationUpdate(new HeadRotation(player.lastXRot, player.lastYRot), new HeadRotation(player.xRot, player.yRot), deltaXRot, deltaYRot);
            player.checkManager.onRotationUpdate(update);
        } else if (hasPosition && positionMoved(player, x, y, z)) {
            // A movement packet with no rotation still occupies a tick. Checks that reason about the gaps
            // between rotations need to know one passed, and the rotation sequence deliberately does not
            // count it, so this is a separate, narrower signal. The movement requirement matches the
            // reference implementation, which only synthesises the event when the position actually moved.
            player.checkManager.onNoRotationUpdate();
        }

        if (hasPosition) {
            Vector3d position = new Vector3d(x, y, z);
            Vector3d clampVector = VectorUtils.clampVector(position);
            final PositionUpdate update = new PositionUpdate(new Vector3d(player.x, player.y, player.z), position, onGround, teleportData.getSetback(), teleportData.getTeleportData(), teleportData.isTeleport());

            // Stupidity doesn't care about 0.03
            if (!player.packetStateData.lastPacketWasOnePointSeventeenDuplicate) {
                player.filterMojangStupidityOnMojangStupidity = clampVector;
            }

            if (!player.inVehicle() && !player.packetStateData.lastPacketWasOnePointSeventeenDuplicate) {
                player.lastX = player.x;
                player.lastY = player.y;
                player.lastZ = player.z;

                player.x = clampVector.getX();
                player.y = clampVector.getY();
                player.z = clampVector.getZ();

                player.checkManager.onPositionUpdate(update);
            } else if (update.isTeleport()) { // Mojang doesn't use their own exit vehicle field to leave vehicles, manually call the setback handler
                player.getSetbackTeleportUtil().onPredictionComplete(new PredictionComplete(0, update, true));
            }
        }

        player.packetStateData.didLastLastMovementIncludePosition = player.packetStateData.didLastMovementIncludePosition;
        player.packetStateData.didLastMovementIncludePosition = hasPosition;

        if (!player.packetStateData.lastPacketWasTeleport) {
            player.packetStateData.didSendMovementBeforeTickEnd = true;
        }

        if (!event.isCancelled()) {
            player.checkManager.getBaritone().onMovement(hasPosition, hasLook);
        }
        player.packetStateData.horseInteractCausedForcedRotation = false;
    }

    public static void finishRaycasts(PlayerData player, Turn turn) {
        if (!player.packetStateData.pendingRaycast) return;
        player.packetStateData.pendingRaycast = false;
        player.checkManager.getPacketCheck(EntityActionProcessor.class).finishRaycasts(turn);
        handleQueuedPlaces(player, turn);
        handleQueuedBreaks(player, turn);
        player.checkManager.getBlockPlaceCheck(BlockRayCast.class).finishRaycasts(turn);
    }

    private static void discardLookBoundary(PlayerData player) {
        player.checkManager.getPacketCheck(EntityActionProcessor.class).clearRaycasts();
        player.checkManager.getBlockPlaceCheck(BlockRayCast.class).clearPendingRaycasts();
        finishRaycasts(player, null);
    }

    private static void handleDigging(PlayerData player, PacketReceiveEvent event) {
        player.lastBlockBreak = System.currentTimeMillis();

        final WrapperPlayClientPlayerDigging packet = new WrapperPlayClientPlayerDigging(event);
        final DiggingAction action = packet.getAction();

        if (action != DiggingAction.START_DIGGING
                && action != DiggingAction.FINISHED_DIGGING
                && action != DiggingAction.CANCELLED_DIGGING) {
            return;
        }

        var world = player.compensatedWorld;
        var state = world.getKnownBlock(packet.getBlockPosition());
        var blockType = state == null ? null : state.getType();
        final BlockBreak blockBreak = new BlockBreak(packet.getBlockPosition(), packet.getBlockFace(), packet.getBlockFaceId(),
                action, packet.getSequence(), state);

        if (action == DiggingAction.START_DIGGING) {
            blockBreak.raycastEvidence = Raycast.captureDiggingStart(player, player.inventory.getHeldItem().getType().getPlacedType(),
                    blockBreak.position, blockBreak.face);
            if (player.checkManager.getBlockPlaceCheck(BlockRayCast.class).isDebug()) Raycast.log(blockBreak.raycastEvidence);
        }
        player.checkManager.onBlockBreak(blockBreak);

        var baritone = player.checkManager.getBaritone();
        AutoclickerD miningCadence = player.checkManager.getCheck(AutoclickerD.class);
        FastBreakB legacyFastBreak = player.checkManager.getCheck(FastBreakB.class);
        boolean recordBaritone = baritone.isEnabled();
        boolean recordCadence = miningCadence.isEnabled();
        boolean recordLegacyTiming = legacyFastBreak.isEnabled();
        if (recordBaritone || recordCadence || recordLegacyTiming) {
            boolean breakable = blockType != null && (action != DiggingAction.START_DIGGING || BREAKABLE.apply(blockType));
            boolean nonInstant = (recordCadence || recordLegacyTiming)
                    && player.checkManager.getCheck(FastBreak.class).tracksNonInstantBreak(blockBreak);
            long receivedAt = System.nanoTime();
            event.getPostTasks().add(() -> {
                boolean accepted = breakable && !event.isCancelled() && !blockBreak.isCancelled();
                if (recordBaritone) baritone.onDig(blockBreak, accepted, receivedAt);
                if (recordCadence)
                    miningCadence.onDig(blockBreak, accepted, nonInstant, receivedAt);
                if (recordLegacyTiming) legacyFastBreak.onDig(blockBreak, accepted, nonInstant);
            });
        }

        if (blockBreak.isCancelled()) {
            event.setCancelled(true);
            player.onPacketCancel();
            player.resyncPosition(blockBreak.position, packet.getSequence());
            return;
        }

        if (action == DiggingAction.CANCELLED_DIGGING && player.isBreakExploitFix()
                && (blockType == StateTypes.COBWEB || blockType == null && blockBreak.position.equals(player.packetStateData.lastDigWebLoc))
                && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_20_5)) {
            player.packetStateData.lastDigWebLoc = null;
        }

        if (action == DiggingAction.FINISHED_DIGGING && blockType != null && BREAKABLE.apply(blockType)) {
            // TODO: Move this handling into a dedicated check.
            // Restrict the exception to cobwebs: protected blocks and high latency can produce different start
            // and finish positions, and vanilla clients may send ABORT_DIGGING unexpectedly.
            if (player.isBreakExploitFix() &&
                    blockType == StateTypes.COBWEB
                    && player.packetStateData.lastDigWebLoc != null
                    && !player.packetStateData.lastDigWebLoc.equals(packet.getBlockPosition())
                    && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_20_5)) {
                event.setCancelled(true);
                // Some 1.20.6+ clients send FINISHED_DIGGING without START_DIGGING. FastBreak then has no
                // start-to-finish interval to check, so return before applying the reported block change.
                return;
            }
            if (blockBreak.raycastEvidence != null && blockBreak.raycastEvidence.result().definiteMatch()) {
                event.getPostTasks().add(() -> {
                    if (event.isCancelled() || !world.canPredictSequence(blockBreak.sequence) || !sameBlock(world, blockBreak)) return;
                    world.startPredicting();
                    try {
                        world.updateBlock(blockBreak.position.x, blockBreak.position.y, blockBreak.position.z, 0);
                    } finally {
                        world.stopPredicting(blockBreak.sequence);
                    }
                });
            }
            player.packetStateData.lastDigWebLoc = null;
        }

        if (action == DiggingAction.START_DIGGING) {
            if (state != null && BlockBreakSpeed.getBlockDamage(player, state) >= 1) {
                if (blockBreak.raycastEvidence.received().definiteMatch()) {
                    event.getPostTasks().add(() -> {
                        if (!event.isCancelled()) predictInstantBreak(player, blockBreak);
                    });
                } else {
                    blockBreak.instantPrediction = true;
                }
            }
            if (blockType == StateTypes.COBWEB) player.packetStateData.lastDigWebLoc = blockBreak.position;
            else if (blockType == null) player.packetStateData.lastDigWebLoc = null;
            event.getPostTasks().add(() -> {
                if (!event.isCancelled() && !player.compensatedWorld.isReplacingWorld()) player.queuedBreaks.add(blockBreak);
            });
        } else if (action == DiggingAction.FINISHED_DIGGING && blockType == null) {
            player.packetStateData.lastDigWebLoc = null;
        }
        world.handleBlockBreakPrediction(packet);
    }

    private static boolean sameBlock(CompensatedWorld world, BlockBreak dig) {
        var state = world.getKnownBlock(dig.position);
        return state != null && dig.block != null && state.getGlobalId() == dig.block.getGlobalId();
    }

    private static void predictInstantBreak(PlayerData player, BlockBreak dig) {
        var world = player.compensatedWorld;
        if (!world.canPredictSequence(dig.sequence) || !sameBlock(world, dig)) return;
        var version = player.getClientVersion();
        var replacement = version.isNewerThanOrEquals(ClientVersion.V_1_13) && Materials.isWaterSource(version, dig.block)
                ? StateTypes.WATER.createBlockState(CompensatedWorld.blockVersion) : WrappedBlockState.getByGlobalId(0);
        world.startPredicting();
        try {
            player.blockHistory.add(new BlockModification(dig.block, replacement, dig.position,
                    WatchNekoAPI.INSTANCE.getTickManager().currentTick, BlockModification.Cause.START_DIGGING));
            world.updateBlock(dig.position, replacement);
        } finally {
            world.stopPredicting(dig.sequence);
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PlayerData player = WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());
        if (player == null) return;
        if (player.checkManager.wasRejectedByExperimentalCrash(event)) {
            if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())
                    || event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END) discardLookBoundary(player);
            if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType()))
                player.checkManager.onUncertainAimTick();
            return;
        }

        if (event.getConnectionState() != ConnectionState.PLAY) {
            // Allow checks to listen to configuration packets
            if (event.getConnectionState() != ConnectionState.CONFIGURATION) return;
            player.checkManager.onPacketReceive(event);
            return;
        }

        handlePlayPacket(player, event);
    }

    private static void recordRawMovement(PlayerData player, PacketReceiveEvent event, WrapperPlayClientPlayerFlying flying) {
        final var session = RecordingSessions.active(player.uuid).orElse(null);
        if (session == null || !session.localReplay() || session.isClosed() || session.isPaused()) {
            return;
        }
        final AnalysisA analysis = player.checkManager.getRotationCheck(AnalysisA.class);
        if (analysis == null) {
            return;
        }
        final long now = System.nanoTime();
        final Location pose = flying.getLocation();
        final boolean hasPosition = flying.hasPositionChanged();
        final boolean hasLook = flying.hasRotationChanged();
        final Double x = hasPosition && Double.isFinite(pose.getX()) ? pose.getX() : null;
        final Double y = hasPosition && Double.isFinite(pose.getY()) ? pose.getY() : null;
        final Double z = hasPosition && Double.isFinite(pose.getZ()) ? pose.getZ() : null;
        final Float yaw = hasLook && Float.isFinite(pose.getYaw()) ? pose.getYaw() : null;
        final Float pitch = hasLook && Float.isFinite(pose.getPitch()) ? pose.getPitch() : null;
        analysis.recordMovement(now, event.getPacketType().getName(), flying.isOnGround(),
                x, y, z, yaw, pitch, hasPosition, hasLook);
    }

    static void dispatchSyntheticPlayPacket(PlayerData player, PacketReceiveEvent event) {
        if (player.checkManager.wasRejectedByExperimentalCrash(event)) {
            if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END) discardLookBoundary(player);
            return;
        }
        handlePlayPacket(player, event);
    }

    static void handlePlayPacket(PlayerData player, PacketReceiveEvent event) {
        player.packetStateData.inboundOrder++;
        boolean isFlying = WrapperPlayClientPlayerFlying.isFlying(event.getPacketType());
        // Cancelled input must not enter the simulation
        if (event.isCancelled()
                && (isFlying
                || event.getPacketType() == PacketType.Play.Client.VEHICLE_MOVE
                || event.getPacketType() == PacketType.Play.Client.TELEPORT_CONFIRM)) {
            if (isFlying
                    || event.getPacketType() == PacketType.Play.Client.VEHICLE_MOVE
                    || event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END) discardLookBoundary(player);
            player.checkManager.getCheck(PacketOrderP.class).onUncertainTick();
            player.checkManager.onUncertainAimTick();
            return;
        }

        // Determine if teleport BEFORE we call the pre-prediction vehicle
        if (event.getPacketType() == PacketType.Play.Client.VEHICLE_MOVE) {
            WrapperPlayClientVehicleMove move = new WrapperPlayClientVehicleMove(event);
            Vector3d position = move.getPosition();
            player.packetStateData.lastPacketWasTeleport = player.getSetbackTeleportUtil().checkVehicleTeleportQueue(position.getX(), position.getY(), position.getZ());
        }

        TeleportAcceptData teleportData = null;
        WrapperPlayClientTeleportConfirm teleportConfirm = null;
        if (TELEPORT_CONTAINS_POSITION && event.getPacketType() == PacketType.Play.Client.TELEPORT_CONFIRM) {
            teleportConfirm = new WrapperPlayClientTeleportConfirm(event);

            if (!Double.isFinite(teleportConfirm.getX()) || !Double.isFinite(teleportConfirm.getY()) || !Double.isFinite(teleportConfirm.getZ()) || !Float.isFinite(teleportConfirm.getYaw()) || !Float.isFinite(teleportConfirm.getPitch())) {
                event.setCancelled(true);
                player.onPacketCancel();
                return;
            }
            if (!player.getSetbackTeleportUtil().pendingTeleports.isEmpty()
                    && !player.getSetbackTeleportUtil().isPendingTeleport(teleportConfirm.getTeleportId())) {
                event.setCancelled(true);
                player.onPacketCancel();
                return;
            }

            Vector3d position = VectorUtils.clampVector(teleportConfirm.getX(), teleportConfirm.getY(), teleportConfirm.getZ());
            teleportData = player.getSetbackTeleportUtil().checkTeleportQueue(position.getX(), position.getY(), position.getZ(), teleportConfirm.getTeleportId());
            player.packetStateData.lastPacketWasTeleport = teleportData.isTeleport();
        } else if (event.getPacketType() == PacketType.Play.Client.TELEPORT_CONFIRM
                && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_9)
                && PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_9)) {
            WrapperPlayClientTeleportConfirm confirm = new WrapperPlayClientTeleportConfirm(event);
            if (!player.getSetbackTeleportUtil().pendingTeleports.isEmpty()
                    && !player.getSetbackTeleportUtil().isPendingTeleport(confirm.getTeleportId())) {
                event.setCancelled(true);
                player.onPacketCancel();
                return;
            }
        }

        if (isFlying) {
            player.serverOpenedInventoryThisTick = false;

            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            recordRawMovement(player, event, flying);

            Vector3d position = VectorUtils.clampVector(flying.getLocation().getPosition());
            // Teleports must be POS LOOK. On 26.3+ the confirmation packet carries the position instead.
            teleportData = !TELEPORT_CONTAINS_POSITION && flying.hasPositionChanged() && flying.hasRotationChanged() ? player.getSetbackTeleportUtil().checkTeleportQueue(position.getX(), position.getY(), position.getZ()) : new TeleportAcceptData();
            player.packetStateData.lastPacketWasTeleport = teleportData.isTeleport();

            if (flying.hasRotationChanged() && !flying.hasPositionChanged() && !flying.isOnGround() && !flying.isHorizontalCollision()) {
                List<RotationData> rotations = new ArrayList<>();

                for (RotationData data : player.pendingRotations) {
                    rotations.add(data);
                    if (!data.isAccepted()) {
                        break;
                    }
                }

                // reverse to handle the unaccepted possibility first
                Collections.reverse(rotations);

                for (RotationData data : rotations) {
                    if (data.getYaw() == flying.getLocation().getYaw() && data.getPitch() == flying.getLocation().getPitch() && data.getTransaction() == player.getLastTransactionReceived()) {
                        player.packetStateData.lastPacketWasTeleport = true;
                        data.accept(); // we could be wrong (especially in vehicles), don't remove this
                        break;
                    }
                }
            }

            player.packetStateData.lastPacketWasOnePointSeventeenDuplicate = isMojangStupid(player, event, flying);
        }

        if ((teleportConfirm != null && teleportData != null && teleportData.isTeleport())
                || (player.inVehicle() ? event.getPacketType() == PacketType.Play.Client.VEHICLE_MOVE : isFlying && !player.packetStateData.lastPacketWasOnePointSeventeenDuplicate)) {
            // Update knockback and explosions immediately, before anything can setback
            int kbEntityId = player.inVehicle() ? player.getRidingVehicleId() : player.entityID;

            VelocityData calculatedFirstBreadKb = player.checkManager.getKnockbackHandler().calculateFirstBreadKnockback(kbEntityId, player.lastTransactionReceived.get());
            VelocityData calculatedRequireKb = player.checkManager.getKnockbackHandler().calculateRequiredKB(kbEntityId, player.lastTransactionReceived.get(), false);
            player.firstBreadKB = calculatedFirstBreadKb == null ? player.firstBreadKB : calculatedFirstBreadKb;
            player.likelyKB = calculatedRequireKb == null ? player.likelyKB : calculatedRequireKb;

            VelocityData calculateFirstBreadExplosion = player.checkManager.getExplosionHandler().getFirstBreadAddedExplosion(player.lastTransactionReceived.get());
            VelocityData calculateRequiredExplosion = player.checkManager.getExplosionHandler().getPossibleExplosions(player.lastTransactionReceived.get(), false);
            player.firstBreadExplosion = calculateFirstBreadExplosion == null ? player.firstBreadExplosion : calculateFirstBreadExplosion;
            player.likelyExplosions = calculateRequiredExplosion == null ? player.likelyExplosions : calculateRequiredExplosion;
        }

        player.checkManager.onPrePredictionReceivePacket(event);

        // The player flagged crasher or timer checks, therefore we must protect predictions against these attacks
        if (event.isCancelled() && (teleportConfirm != null || isFlying || event.getPacketType() == PacketType.Play.Client.VEHICLE_MOVE)) {
            discardLookBoundary(player);
            player.packetStateData.cancelDuplicatePacket = false;
            player.checkManager.getCheck(PacketOrderP.class).onUncertainTick();
            player.checkManager.onUncertainAimTick();
            player.packetStateData.lastPacketWasOnePointSeventeenDuplicate = false;
            player.packetStateData.lastPacketWasTeleport = false;
            return;
        }

        if (teleportConfirm != null && teleportData != null && teleportData.isTeleport()) {
            player.serverOpenedInventoryThisTick = false;
            handleFlying(player, teleportConfirm.getX(), teleportConfirm.getY(), teleportConfirm.getZ(), teleportConfirm.getYaw(), teleportConfirm.getPitch(), true, true, false, teleportData, event);
        }

        if (isFlying) {
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            Location pos = flying.getLocation();
            boolean ignoreRotation = player.packetStateData.lastPacketWasOnePointSeventeenDuplicate && player.isIgnoreDuplicatePacketRotation();
            handleFlying(player, pos.getX(), pos.getY(), pos.getZ(), ignoreRotation ? 0 : pos.getYaw(), ignoreRotation ? 0 : pos.getPitch(), flying.hasPositionChanged(), flying.hasRotationChanged() && !ignoreRotation, flying.isOnGround(), teleportData, event);
        }

        if (event.getPacketType() == PacketType.Play.Client.VEHICLE_MOVE && player.inVehicle()) {
            WrapperPlayClientVehicleMove move = new WrapperPlayClientVehicleMove(event);
            Vector3d position = move.getPosition();

            player.lastX = player.x;
            player.lastY = player.y;
            player.lastZ = player.z;

            Vector3d clamp = VectorUtils.clampVector(position);
            player.x = clamp.getX();
            player.y = clamp.getY();
            player.z = clamp.getZ();

            player.xRot = move.getYaw();
            player.yRot = move.getPitch();

            final VehiclePositionUpdate update = new VehiclePositionUpdate(clamp, position, move.getYaw(), move.getPitch(), player.packetStateData.lastPacketWasTeleport);
            player.checkManager.onVehiclePositionUpdate(update);

            player.packetStateData.receivedSteerVehicle = false;
        }

        var type = event.getPacketType();
        if (type == PacketType.Play.Client.PLAYER_DIGGING || type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || type == PacketType.Play.Client.USE_ITEM || type == PacketType.Play.Client.INTERACT_ENTITY
                || type == PacketType.Play.Client.ATTACK) player.packetStateData.pendingRaycast = true;

        if (type == PacketType.Play.Client.PLAYER_DIGGING) {
            handleDigging(player, event);
        }

        if (type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            WrapperPlayClientPlayerBlockPlacement packet = new WrapperPlayClientPlayerBlockPlacement(event);
            player.lastBlockPlaceUseItem = System.currentTimeMillis();

            ItemStack placedWith = player.inventory.getHeldItem();
            if (packet.getHand() == InteractionHand.OFF_HAND) {
                placedWith = player.inventory.getOffHand();
            }

            // This is the use item packet
            if (packet.getFace() == BlockFace.OTHER && PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_9)) {
                queuePlace(player, event, captureUseItem(player, packet.getHand(), packet.getSequence()));
            } else {
                StateType held = placedWith.getType().getPlacedType();
                var profile = held == StateTypes.SCAFFOLDING ? Raycast.PickProfile.SCAFFOLD_PLACE
                        : held == null ? Raycast.PickProfile.BLOCK_USE : Raycast.PickProfile.PLACE;
                Raycast.BlockHitResult pick = Raycast.pickBlock(player, profile, packet.getHand(), held,
                        packet.getBlockPosition(), packet.getFace());
                BlockPlace blockPlace = new BlockPlace(player, packet.getHand(), packet.getBlockPosition(),
                        packet.getFaceId(), packet.getFace(), placedWith, pick, packet.getSequence(), placementCursor(player, packet));
                blockPlace.isInside = packet.getInsideBlock().orElse(false);
                var click = new BlockPlaceSnapshot.Click(blockPlace.position, blockPlace.getFace(), blockPlace.getFaceId(),
                        blockPlace.cursor, blockPlace.isInside, blockPlace.clickedStateId);

                player.checkManager.onBlockPlace(blockPlace);

                boolean shouldBlockMovement = player.getSetbackTeleportUtil().shouldBlockMovement();
                if (event.isCancelled() || blockPlace.isCancelled() || shouldBlockMovement) { // The player tried placing blocks in air/water
                    if (player.checkManager.getBlockPlaceCheck(BlockRayCast.class).isDebug()) {
                        LogUtil.info("[PlaceDebug] " + player.getName()
                                + " cancel-place eventCancelled=" + event.isCancelled()
                                + " blockPlaceCancelled=" + blockPlace.isCancelled()
                                + " shouldBlockMovement=" + shouldBlockMovement
                                + " blockOffsets=" + player.getSetbackTeleportUtil().blockOffsets
                                + " pos=" + blockPlace.position
                                + " face=" + blockPlace.getFace()
                                + " seq=" + blockPlace.sequence
                                + " item=" + placedWith.getType());
                    }

                    if (!event.isCancelled()) {
                        event.setCancelled(true);
                        player.onPacketCancel();
                    }

                    Vector3i facePos = new Vector3i(packet.getBlockPosition().getX() + packet.getFace().getModX(), packet.getBlockPosition().getY() + packet.getFace().getModY(), packet.getBlockPosition().getZ() + packet.getFace().getModZ());

                    // Ends the client prediction introduced in 1.19+
                    if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_19) && PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_19)) {
                        player.user.sendPacket(new WrapperPlayServerAcknowledgeBlockChanges(packet.getSequence()));
                    } else { // The client isn't smart enough to revert changes
                        player.resyncPosition(packet.getBlockPosition());
                        player.resyncPosition(facePos);
                    }

                    // Stop inventory desync from cancelling place
                    if (player.user != null) {
                        if (packet.getHand() == InteractionHand.MAIN_HAND) {
                            ItemStack mainHand = player.inventory.getHeldItem();
                            player.user.sendPacket(new WrapperPlayServerSetSlot(0, player.inventory.stateID, 36 + player.packetStateData.lastSlotSelected, mainHand));
                        } else {
                            ItemStack offHand = player.inventory.getOffHand();
                            player.user.sendPacket(new WrapperPlayServerSetSlot(0, player.inventory.stateID, 45, offHand));
                        }
                    }

                } else { // Legit place
                    player.checkManager.getBaritone().onPlaceRequest(blockPlace);
                    player.checkManager.getBlockPlaceCheck(ScaffoldProcessor.class).onPlaceRequest(blockPlace);
                    queuePlace(player, event, new BlockPlaceSnapshot(packet.getHand(), packet.getSequence(), player.isSneaking, placedWith,
                            player.inventory.getHeldItem().isEmpty() && player.inventory.getOffHand().isEmpty(),
                            player.packetStateData.lastSlotSelected, pick, click));
                }
            }
        }

        if (type == PacketType.Play.Client.USE_ITEM) {
            WrapperPlayClientUseItem packet = new WrapperPlayClientUseItem(event);
            queuePlace(player, event, captureUseItem(player, packet.getHand(), packet.getSequence()));
            player.lastBlockPlaceUseItem = System.currentTimeMillis();
        }

        if (type == PacketType.Play.Client.CLIENT_TICK_END && player.supportsEndTick()) {
            if (event.isCancelled()) discardLookBoundary(player);
            else finishRaycasts(player, null);
        }

        // Call the packet checks last as they can modify the contents of the packet
        // Such as the NoFallA check setting the player to not be on the ground
        if (player.movementSimulation.isUnified() && !event.isCancelled()
                && !player.packetStateData.lastPacketWasTeleport && !player.packetStateData.lastPacketWasOnePointSeventeenDuplicate) {
            if (player.movementSimulation.endsTick(event.getPacketType(), player.supportsEndTick(), player.inVehicle())) {
                player.movementCheckRunner.finishClientTick();
            }
        }
        player.checkManager.onPacketReceive(event);

        if (player.packetStateData.cancelDuplicatePacket) {
            event.setCancelled(true);
            player.packetStateData.cancelDuplicatePacket = false;
        }

        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END) {
            if (!event.isCancelled() && PlayerPickPositions.enabled(player))
                player.compensatedEntities.playerPickPositions.finishClientTick();
            resetAfterTickEnd(player);
        }

        // Finally, remove the packet state variables on this packet
        player.packetStateData.groundContactBeforeTick = null;
        player.packetStateData.lastPacketWasOnePointSeventeenDuplicate = false;
        player.packetStateData.lastPacketWasTeleport = false;
    }

    private static void resetAfterTickEnd(PlayerData player) {
        player.checkManager.getCheck(PacketOrderP.class).onClientTickEnd();
        player.serverOpenedInventoryThisTick = false;
        if (!player.packetStateData.didSendMovementBeforeTickEnd) {
            player.packetStateData.didLastLastMovementIncludePosition = player.packetStateData.didLastMovementIncludePosition;
            player.packetStateData.didLastMovementIncludePosition = false;
        }
        player.packetStateData.didSendMovementBeforeTickEnd = false;
        player.packetStateData.selectedSlotChangedThisTick = false;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getConnectionState() != ConnectionState.PLAY) return;
        PlayerData player = WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());
        if (player == null) return;

        if (player.movementSimulation.isUnified() && event.getPacketType() == PacketType.Play.Server.BUNDLE) {
            player.movementReceipts.bundleDelimiter(event);
        }

        if (event.getPacketType() == PacketType.Play.Server.OPEN_WINDOW) {
            player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), () -> player.serverOpenedInventoryThisTick = true);
        }

        player.checkManager.onPacketSend(event);
    }
}
