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
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.data.packetentity.dragon.PacketEntityEnderDragonPart;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.ReachUtils;
import cc.watchneko.utils.nmsutil.raycast.Raycast;
import cc.watchneko.utils.nmsutil.raycast.RaycastContext;
import cc.watchneko.utils.nmsutil.raycast.RaySegment;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.util.Vector3d;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.List;

import static com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying.isFlying;

// You may not copy the check unless you are licensed under GPL
abstract class AttackCheck extends Check {
    private final ResultType violation;

    private static final CheckResult NONE = new CheckResult(ResultType.NONE, "");
    // Keep one attack per target until the next movement or client tick-end packet.
    private final Int2ObjectMap<AttackSnapshot> playerAttackQueue = new Int2ObjectOpenHashMap<>();
    private double threshold;

    AttackCheck(PlayerData player, ResultType violation) {
        super(player);
        this.violation = violation;
    }

    void clearPendingAttacks() {
        playerAttackQueue.clear();
    }

    void finishPendingAttacks(boolean canCheck, RaycastContext.Turn turn) {
        if (playerAttackQueue.isEmpty()) return;
        if (!canCheck || !isDetectionEnabled() || player.packetStateData.lastPacketWasTeleport) {
            playerAttackQueue.clear();
        } else {
            checkPendingAttacks(turn);
        }
    }

    static boolean finishesPendingAttacks(PacketTypeCommon packetType, boolean duplicateMovement) {
        // These packets carry the next look or mark the end of the tick that could report it.
        return packetType == PacketType.Play.Client.CLIENT_TICK_END || (!duplicateMovement && isFlying(packetType));
    }

    boolean onAttack(int entityId, Raycast.EntityFrame frame) {
        if (!isDetectionEnabled() || player.packetStateData.lastPacketWasTeleport) return false;
        if (player.getSetbackTeleportUtil().shouldBlockMovement()) return blocksInvalidAttacks();

        PacketEntity entity = player.compensatedEntities.entityMap.get(entityId);
        if (entity == null || entity instanceof PacketEntityEnderDragonPart) {
            playerAttackQueue.remove(entityId);
            return blocksInvalidAttacks() && player.compensatedEntities.serverPositionsMap.containsKey(entityId);
        }

        if (entity.isDead || entity.riding != null || player.inVehicle()) return false;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return false;
        if (entity.type == EntityTypes.ARMOR_STAND && frame.client().isOlderThan(ClientVersion.V_1_8)) return false;
        if (entity.type != EntityTypes.END_CRYSTAL
                && (!entity.isLivingEntity || entity.type == EntityTypes.BOAT
                || entity.type == EntityTypes.CHEST_BOAT || entity.type == EntityTypes.SHULKER)) return false;

        if (playerAttackQueue.size() > 10) return blocksInvalidAttacks();

        List<SimpleCollisionBox> boxes = new ArrayList<>(frame.boxes());
        if (boxes.isEmpty()) {
            playerAttackQueue.remove(entityId);
            return false;
        }
        // Keep hits between discrete interpolation steps legal.
        SimpleCollisionBox envelope;
        if (entity.type == EntityTypes.END_CRYSTAL) {
            Vector3d position = entity.trackedServerPosition.getPos();
            envelope = new SimpleCollisionBox(position.subtract(1, 0, 1), position.add(1, 2, 1));
        } else {
            envelope = frame.envelope();
        }
        if (!boxes.get(0).sameBounds(envelope)) boxes.add(0, envelope);
        for (SimpleCollisionBox box : boxes) expandTarget(box, frame);
        List<LookDirection> looks = new ArrayList<>(3);
        for (var look : reachLooks(frame.client(), frame.looks())) {
            var vector = ReachUtils.getLook(player, look.yaw(), look.pitch());
            looks.add(new LookDirection(vector.getX(), vector.getY(), vector.getZ()));
        }
        AttackSnapshot attack = new AttackSnapshot(frame.order(), entity, frame.origin(), boxes,
                frame.eyeHeights(), frame.range(), looks, frame.client());
        playerAttackQueue.put(entityId, attack);

        return cancelAttack(attack);
    }

    boolean blocksInvalidAttacks() {
        return false;
    }

    boolean cancelAttack(AttackSnapshot attack) {
        return false;
    }

    private void checkPendingAttacks(RaycastContext.Turn turn) {
        LookDirection turnLook = null;
        if (turn != null && turn.look() != null && Float.isFinite(turn.look().yaw()) && Float.isFinite(turn.look().pitch())) {
            var v = ReachUtils.getLook(player, turn.look().yaw(), turn.look().pitch());
            turnLook = new LookDirection(v.getX(), v.getY(), v.getZ());
        }
        for (Int2ObjectMap.Entry<AttackSnapshot> entry : playerAttackQueue.int2ObjectEntrySet()) {
            AttackSnapshot attack = entry.getValue();
            PacketEntity target = attack.target();
            if (player.compensatedEntities.entityMap.get(entry.getIntKey()) != target) continue;

            CheckResult result = attack.check(turnLook);
            if (isDebug()) LogUtil.info("Raycast actionId=" + attack.order() + " profile=" + getCheckName()
                    + " client=" + attack.client() + " entity=" + entry.getIntKey() + " result=" + result.type());
            if (result.type() == violation) {
                String type = "type=" + target.type.getName().getKey();
                flagAndAlert(result.verbose().isEmpty() ? type : result.verbose() + ", " + type);
            }
        }

        playerAttackQueue.clear();
    }

    private void expandTarget(SimpleCollisionBox targetBox, Raycast.EntityFrame frame) {
        // Vanilla picking expands entity boxes on 1.7 and 1.8.
        if (frame.client().isOlderThan(ClientVersion.V_1_9)) {
            targetBox.expand(0.1f);
        }

        targetBox.expand(threshold + Raycast.entityHitboxMargin(player));

        // At attack time the last movement packet describes the origin captured for the attack.
        if (!frame.positionReported() || frame.canSkipTicks()) {
            targetBox.expand(frame.movementThreshold());
        }
    }

    record LookDirection(double x, double y, double z) {}

    static List<RaycastContext.Look> reachLooks(ClientVersion client, List<RaycastContext.Look> observed) {
        if (observed.isEmpty()) return List.of();
        var current = observed.get(0);
        var previous = observed.size() > 1 ? observed.get(1) : current;
        var looks = new ArrayList<RaycastContext.Look>(3);
        looks.add(current);
        if (client.isNewerThanOrEquals(ClientVersion.V_1_8))
            looks.add(new RaycastContext.Look(previous.yaw(), current.pitch()));
        if (client.isNewerThanOrEquals(ClientVersion.V_1_9)) looks.add(previous);
        return List.copyOf(looks);
    }

    record AttackSnapshot(long order, PacketEntity target, Vector3d from, List<SimpleCollisionBox> boxes,
                          double[] eyeHeights, double maxReach, List<LookDirection> looks, ClientVersion client) {
        AttackSnapshot {
            boxes = List.copyOf(boxes);
            eyeHeights = eyeHeights.clone();
            looks = List.copyOf(looks);
        }

        boolean isOutOfRange() {
            if (eyeHeights.length == 0 || boxes.isEmpty()) return false;
            for (SimpleCollisionBox box : boxes) {
                if (ReachUtils.getMinReachToBox(from, eyeHeights, box) <= maxReach) return false;
            }
            return true;
        }

        CheckResult check(LookDirection turnLook) {
            if (eyeHeights.length == 0 || boxes.isEmpty() || (looks.isEmpty() && turnLook == null)) return NONE;
            double minDistance = Double.POSITIVE_INFINITY;
            RaySegment.Scratch scratch = new RaySegment.Scratch();
            // Extend the ray beyond the limit to distinguish a miss from an out-of-range intersection.
            double rayLength = maxReach + 3;
            Vector3dm eyePos = new Vector3dm(from.getX(), 0, from.getZ());
            for (double eyeHeight : eyeHeights) {
                eyePos.setY(from.getY() + eyeHeight);
                for (SimpleCollisionBox box : boxes) {
                    if (ReachUtils.isVecInside(box, eyePos)) return NONE;
                }
                for (var direction : looks) {
                    var look = new Vector3dm(direction.x(), direction.y(), direction.z());
                    RaySegment ray = RaySegment.from(eyePos, look, rayLength);
                    for (SimpleCollisionBox box : boxes) {
                        double distance = Math.sqrt(scratch.intersectDistanceSquared(ray, box));
                        if (distance <= maxReach) return NONE;
                        minDistance = Math.min(minDistance, distance);
                    }
                }
                if (turnLook != null) {
                    var look = new Vector3dm(turnLook.x(), turnLook.y(), turnLook.z());
                    RaySegment ray = RaySegment.from(eyePos, look, rayLength);
                    for (SimpleCollisionBox box : boxes) {
                        double distance = Math.sqrt(scratch.intersectDistanceSquared(ray, box));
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
        this.threshold = config.getDoubleElse(getConfigName() + ".threshold",
                config.getDoubleElse("Reach.threshold", 0.0005));
    }

    enum ResultType {
        REACH, HITBOX, NONE
    }

    record CheckResult(ResultType type, String verbose) {}
}
