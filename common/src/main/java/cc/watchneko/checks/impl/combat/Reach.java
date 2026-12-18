// This file was designed and is an original check for Grim
// Copyright (C) 2021 DefineOutside
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see <http://www.gnu.org/licenses/>.
package cc.watchneko.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.data.packetentity.dragon.PacketEntityEnderDragonPart;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.ReachUtils;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.List;

import static com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying.isFlying;

// You may not copy the check unless you are licensed under GPL
@CheckData(name = "Reach", setback = 10)
public class Reach extends Check implements PacketCheck {

    private static final CheckResult NONE = new CheckResult(ResultType.NONE, "");
    // Keep one attack per target until the next movement or client tick-end packet.
    private final Int2ObjectMap<AttackSnapshot> playerAttackQueue = new Int2ObjectOpenHashMap<>();
    private boolean cancelImpossibleHits;
    private double threshold;

    public Reach(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (player.disableGrim || player.packetStateData.lastPacketWasTeleport) {
            playerAttackQueue.clear();
            return;
        }
        if (event.isCancelled()) return;

        if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            var action = new WrapperPlayClientInteractEntity(event);
            if (action.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                onAttack(event, action.getEntityId());
            }
        } else if (!playerAttackQueue.isEmpty() && finishesPendingAttacks(event.getPacketType(),
                player.packetStateData.lastPacketWasOnePointSeventeenDuplicate)) {
            checkPendingAttacks();
        }
    }

    static boolean finishesPendingAttacks(PacketTypeCommon packetType, boolean duplicateMovement) {
        // These packets carry the next look or mark the end of the tick that could report it.
        return packetType == PacketType.Play.Client.CLIENT_TICK_END || (!duplicateMovement && isFlying(packetType));
    }

    private void onAttack(PacketReceiveEvent event, int entityId) {
        if (player.getSetbackTeleportUtil().shouldBlockMovement()) {
            event.setCancelled(true);
            player.onPacketCancel();
            return;
        }

        PacketEntity entity = player.compensatedEntities.entityMap.get(entityId);
        if (entity == null || entity instanceof PacketEntityEnderDragonPart) {
            if (shouldModifyPackets() && player.compensatedEntities.serverPositionsMap.containsKey(entityId)) {
                event.setCancelled(true);
                player.onPacketCancel();
            }
            return;
        }

        if (entity.isDead || entity.riding != null || player.inVehicle()) return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return;
        if (entity.type == EntityTypes.ARMOR_STAND && player.getClientVersion().isOlderThan(ClientVersion.V_1_8)) return;
        if (entity.type != EntityTypes.END_CRYSTAL
                && (!entity.isLivingEntity || entity.type == EntityTypes.BOAT
                || entity.type == EntityTypes.CHEST_BOAT || entity.type == EntityTypes.SHULKER)) return;

        if (playerAttackQueue.size() > 10) {
            event.setCancelled(true);
            player.onPacketCancel();
            return;
        }

        AttackSnapshot attack = new AttackSnapshot(entity, new Vector3d(player.x, player.y, player.z),
                getTargetBox(entity), player.getPossibleEyeHeights(),
                player.compensatedEntities.self.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE));
        playerAttackQueue.put(entityId, attack);

        // The closest point gives a lower bound before the client reports its look.
        if (cancelImpossibleHits && shouldModifyPackets() && attack.isOutOfRange()) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
    }

    private void checkPendingAttacks() {
        List<Vector3dm> possibleLookDirs = getPossibleLookDirections();
        for (Int2ObjectMap.Entry<AttackSnapshot> entry : playerAttackQueue.int2ObjectEntrySet()) {
            AttackSnapshot attack = entry.getValue();
            PacketEntity target = attack.target();
            if (player.compensatedEntities.entityMap.get(entry.getIntKey()) != target) continue;

            CheckResult result = attack.check(possibleLookDirs);
            switch (result.type()) {
                case REACH -> {
                    String added = ", type=" + target.type.getName().getKey();
                    flagAndAlert(result.verbose() + added);
                }
                case HITBOX -> {
                    player.checkManager.getCheck(Hitboxes.class).flagAndAlert("type=" + target.type.getName().getKey());
                }
            }
        }

        playerAttackQueue.clear();
    }

    private SimpleCollisionBox getTargetBox(PacketEntity entity) {
        SimpleCollisionBox targetBox;
        if (entity.type == EntityTypes.END_CRYSTAL) {
            Vector3d position = entity.trackedServerPosition.getPos();
            targetBox = new SimpleCollisionBox(position.subtract(1, 0, 1), position.add(1, 2, 1));
        } else {
            targetBox = entity.getPossibleCollisionBoxes();
        }

        // Vanilla picking expands entity boxes on 1.7 and 1.8.
        if (player.getClientVersion().isOlderThan(ClientVersion.V_1_9)) {
            targetBox.expand(0.1f);
        }

        targetBox.expand(threshold);

        // At attack time the last movement packet describes the origin captured for the attack.
        if (!player.packetStateData.didLastMovementIncludePosition || player.canSkipTicks()) {
            targetBox.expand(player.getMovementThreshold());
        }
        return targetBox;
    }

    private List<Vector3dm> getPossibleLookDirections() {
        List<Vector3dm> possibleLookDirs = new ArrayList<>(3);
        possibleLookDirs.add(ReachUtils.getLook(player, player.xRot, player.yRot));
        ClientVersion version = player.getClientVersion();
        if (version.isNewerThanOrEquals(ClientVersion.V_1_8)) {
            // https://bugs.mojang.com/browse/MC-67665
            possibleLookDirs.add(ReachUtils.getLook(player, player.lastXRot, player.yRot));
        }
        if (version.isNewerThanOrEquals(ClientVersion.V_1_9)) {
            possibleLookDirs.add(ReachUtils.getLook(player, player.lastXRot, player.lastYRot));
        }
        return possibleLookDirs;
    }

    record AttackSnapshot(PacketEntity target, Vector3d from, SimpleCollisionBox targetBox, double[] eyeHeights, double maxReach) {
        AttackSnapshot {
            eyeHeights = eyeHeights.clone();
        }

        boolean isOutOfRange() {
            return ReachUtils.getMinReachToBox(from, eyeHeights, targetBox) > maxReach;
        }

        CheckResult check(List<Vector3dm> possibleLookDirs) {
            double minDistance = Double.POSITIVE_INFINITY;
            // Extend the ray beyond the limit to distinguish a miss from an out-of-range intersection.
            double rayLength = maxReach + 3;
            Vector3dm eyePos = new Vector3dm(from.getX(), 0, from.getZ());
            for (double eyeHeight : eyeHeights) {
                eyePos.setY(from.getY() + eyeHeight);
                if (ReachUtils.isVecInside(targetBox, eyePos)) return NONE;

                for (Vector3dm look : possibleLookDirs) {
                    Vector3dm end = eyePos.clone().add(new Vector3dm(
                            look.getX() * rayLength, look.getY() * rayLength, look.getZ() * rayLength));
                    Vector3dm intercept = ReachUtils.calculateIntercept(targetBox, eyePos, end).first();
                    if (intercept != null) {
                        double distance = eyePos.distance(intercept);
                        if (distance <= maxReach) return NONE;
                        minDistance = Math.min(minDistance, distance);
                    }
                }
            }

            if (minDistance == Double.POSITIVE_INFINITY) {
                return new CheckResult(ResultType.HITBOX, "");
            }
            if (minDistance > maxReach) {
                return new CheckResult(ResultType.REACH, String.format("%.5f", minDistance) + " blocks");
            }
            return NONE;
        }
    }

    @Override
    public void onReload(ConfigManager config) {
        this.cancelImpossibleHits = config.getBooleanElse("Reach.block-impossible-hits", true);
        this.threshold = config.getDoubleElse("Reach.threshold", 0.0005);
    }

    enum ResultType {
        REACH, HITBOX, NONE
    }

    record CheckResult(ResultType type, String verbose) {}
}
