package cc.watchneko.checks.impl.pingspoof;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.impl.combat.FairReach;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.data.TrackerData;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.math.GrimMath;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.GameMode;

@CheckData(name = "PingSpoofD", description = "entity position staleness on attack (pending transaction gap)", decay = 0.05)
public final class PingSpoofD extends Check implements PacketCheck {
    private static final double VL_PER_FLAG = 0.5;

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
        int pingTicks = Math.max(1, Math.min(maxPingTicks, (int) Math.ceil(ping / 50.0D)));
        int allowedPending = basePendingAllowance + pingTicks + 2;

        int allowanceMillis = Math.max(250, pingTicks * 50 + 100);
        long now = System.nanoTime();
        if (pendingTransactions < allowedPending + 2) {
            rewardBufferAndVL();
            return;
        }

        if (sent == lastEvidenceReceipt) return;
        var range = player.checkManager.getCheck(FairReach.class).lagReach(targetId, now, allowanceMillis);
        if (range == null) {
            rewardBufferAndVL();
            return;
        }
        lastEvidenceReceipt = sent;
        if (now - lastEvidenceAt > 3_000_000_000L) buffer = 0;
        lastEvidenceAt = now;
        buffer += VL_PER_FLAG;
        if (buffer >= 1.0D) {
            if (flagAndAlert("pending=" + pendingTransactions + " ping=" + ping + "ms position cap="
                    + allowanceMillis + "ms distance=" + range.distance() + " reach=" + range.limit())) {
                player.mitigateDamage();
            }
            buffer = 0;
        }
    }

}
