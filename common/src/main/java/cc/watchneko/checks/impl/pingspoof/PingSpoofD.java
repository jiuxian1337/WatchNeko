package cc.watchneko.checks.impl.pingspoof;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.TrackerData;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.GrimMath;
import cc.watchneko.utils.nmsutil.GetBoundingBox;
import cc.watchneko.utils.nmsutil.ReachUtils;
import cc.watchneko.utils.nmsutil.raycast.Raycast;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.teleport.RelativeFlag;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

@CheckData(name = "PingSpoofD", description = "entity position staleness on attack (pending transaction gap)", decay = 0.05)
public final class PingSpoofD extends Check implements PacketCheck {
    private static final double VL_PER_FLAG = 0.5;
    private static final double REACH_LENIENCY = 0.1;
    private static final int MAX_SAMPLES = 128;
    private static final long INTERPOLATION_NANOS = TimeUnit.MILLISECONDS.toNanos(3 * 65);
    private static final long RETENTION_NANOS = TimeUnit.SECONDS.toNanos(2) + INTERPOLATION_NANOS;

    private final Int2ObjectOpenHashMap<Target> targets = new Int2ObjectOpenHashMap<>();
    private int basePendingAllowance;
    private int maxPingTicks;
    private int lastEvidenceReceipt;
    private long lastEvidenceAt;

    public PingSpoofD(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        super.onReload(config);
        this.basePendingAllowance = Math.max(0, config.getIntElse(getConfigName() + ".base-pending-allowance", 8));
        this.maxPingTicks = GrimMath.clamp(config.getIntElse(getConfigName() + ".max-ping-ticks", 20), 1, 38);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || event.isCancelled()) return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR || player.inVehicle()) {
            return;
        }

        int targetId = CombatPackets.attackTarget(event);
        if (targetId < 0) return;

        PacketEntity entity = player.compensatedEntities.getEntity(targetId);
        if (entity == null || entity.isDead || entity.riding != null || entity.type != EntityTypes.PLAYER) {
            return;
        }

        TrackerData trackerData = player.compensatedEntities.getTrackedEntity(targetId);
        if (trackerData == null) {
            return;
        }

        int sent = trackerData.getLastTransactionHung();
        int pendingTransactions = Math.max(0, sent - player.getLastTransactionReceived());
        int ping = player.getTransactionPing();
        if (ping <= 0) return;
        double tickMillis = player.getTickNanos() / 1_000_000.0;
        int pingTicks = Math.max(1, Math.min(maxPingTicks, (int) Math.ceil(ping / tickMillis)));
        int allowedPending = basePendingAllowance + pingTicks + 2;

        int allowanceMillis = Math.max(250, (int) Math.round(pingTicks * tickMillis + 100));
        long now = System.nanoTime();
        if (pendingTransactions < allowedPending + 2) {
            rewardBufferAndVL();
            return;
        }

        if (sent == lastEvidenceReceipt) return;
        double reach = Raycast.entityInteractionRange(player) + Raycast.entityHitboxMargin(player) + REACH_LENIENCY;
        double distance = lagReach(targetId, entity, now, allowanceMillis, reach);
        if (Double.isNaN(distance)) {
            rewardBufferAndVL();
            return;
        }
        lastEvidenceReceipt = sent;
        if (now - lastEvidenceAt > 3_000_000_000L) buffer = 0;
        lastEvidenceAt = now;
        buffer += VL_PER_FLAG;
        if (buffer >= 1.0D) {
            if (flagAndAlert("pending=" + pendingTransactions + " ping=" + ping + "ms position cap="
                    + allowanceMillis + "ms distance=" + distance + " reach=" + reach)) {
                player.mitigateDamage();
            }
            buffer = 0;
        }
    }

    public void trackPosition(PacketSendEvent event, int entityId, TrackerData tracker, int receipt, boolean relativeMove) {
        if (tracker.getEntityType() != EntityTypes.PLAYER || entityId == player.entityID || !isEnabled()) return;

        Target existing = targets.get(entityId);
        final Target target;
        if (existing == null || existing.tracker != tracker) {
            target = new Target(tracker);
            targets.put(entityId, target);
        } else {
            target = existing;
        }

        boolean unresolved = hasRelativeTeleportPosition(event);
        double x = tracker.getX(), y = tracker.getY(), z = tracker.getZ();
        event.getTasksAfterSend().add(() -> {
            if (targets.get(entityId) != target) return;
            if (event.isCancelled() || unresolved) {
                target.samples.clear();
                target.hasPosition = false;
            } else if (!relativeMove) {
                target.samples.clear();
                target.hasPosition = true;
            } else if (target.hasPosition) {
                long sentAt = System.nanoTime();
                target.samples.addLast(new Sample(sentAt, receipt, x, y, z));
                while (target.samples.size() > MAX_SAMPLES || sentAt - target.samples.getFirst().sentAt() > RETENTION_NANOS) {
                    target.samples.removeFirst();
                }
            }
        });
    }

    public void forgetTarget(int entityId) {
        targets.remove(entityId);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.RESPAWN) {
            targets.clear();
        }
    }

    private double lagReach(int entityId, PacketEntity entity, long now, int compensationMillis, double reach) {
        Target target = targets.get(entityId);
        if (target == null || target.tracker != player.compensatedEntities.getTrackedEntity(entityId)) return Double.NaN;

        long settleNanos = TimeUnit.MILLISECONDS.toNanos(compensationMillis) + INTERPOLATION_NANOS;
        Sample anchor = null;
        for (Sample sample : target.samples) {
            if (now - sample.sentAt() < settleNanos) break;
            anchor = sample;
        }
        if (anchor == null || anchor.receipt() <= player.getLastTransactionReceived()) return Double.NaN;

        double minX = anchor.x(), maxX = anchor.x();
        double minY = anchor.y(), maxY = anchor.y();
        double minZ = anchor.z(), maxZ = anchor.z();
        for (Sample sample : target.samples) {
            if (sample.sentAt() - anchor.sentAt() < 0) continue;
            minX = Math.min(minX, sample.x());
            minY = Math.min(minY, sample.y());
            minZ = Math.min(minZ, sample.z());
            maxX = Math.max(maxX, sample.x());
            maxY = Math.max(maxY, sample.y());
            maxZ = Math.max(maxZ, sample.z());
        }

        var cappedBox = new SimpleCollisionBox(minX, minY, minZ, maxX, maxY, maxZ);
        GetBoundingBox.expandBoundingBoxByEntityDimensions(cappedBox, player, entity);
        if (player.getClientVersion().isOlderThan(ClientVersion.V_1_9)) cappedBox.expand(0.03125);
        double distance = ReachUtils.getMinReachToBox(player, cappedBox);
        if (!(distance > reach) || ReachUtils.getMinReachToBox(player, entity.getPossibleCollisionBoxes()) > reach) return Double.NaN;
        return distance;
    }

    private static boolean hasRelativeTeleportPosition(PacketSendEvent event) {
        if (event.getPacketType() != PacketType.Play.Server.ENTITY_TELEPORT) return false;
        RelativeFlag flags = new WrapperPlayServerEntityTeleport(event).getRelativeFlags();
        return flags != null && (flags.has(RelativeFlag.X) || flags.has(RelativeFlag.Y) || flags.has(RelativeFlag.Z));
    }

    private record Sample(long sentAt, int receipt, double x, double y, double z) {}

    private static final class Target {
        final TrackerData tracker;
        final ArrayDeque<Sample> samples = new ArrayDeque<>();
        boolean hasPosition = true;

        Target(TrackerData tracker) {
            this.tracker = tracker;
        }
    }

}
