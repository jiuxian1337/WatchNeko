package cc.watchneko.checks.impl.pingspoof;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import cc.watchneko.utils.math.LatencyHistogram;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.player.GameMode;

@CheckData(name = "PingSpoofC", description = "Repeated combat latency outliers", decay = 0.05)
public final class PingSpoofC extends Check implements PacketCheck {
    private final LatencyHistogram histogram = new LatencyHistogram();
    private final Evidence evidence = new Evidence();
    private int lastBaselineReceipt;
    private long lastAttack;

    public PingSpoofC(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || event.isCancelled()) return;
        long now = System.currentTimeMillis();
        int ping = player.getTransactionPing();
        if (ping <= 0) return;
        int receipt = player.getLastTransactionReceived();

        if (CombatPackets.attackTarget(event) >= 0 && player.gamemode != GameMode.CREATIVE
                && player.gamemode != GameMode.SPECTATOR && !player.inVehicle()) {
            lastAttack = now;
            if (now - player.lastTransReceived > Math.max(250L, ping * 2L) || histogram.getSize() < 24) return;
            double mean = histogram.mean();
            double deviation = histogram.biasedStdDev(300);
            double z = (ping - mean) / deviation;
            double weight = ping > 100 && histogram.upperTailProbability(ping) <= 0.05 && z >= 3.5
                    ? (z > 4.5 ? 1.0 : 0.5) : 0;
            if (evidence.add(receipt, now, weight)
                    && flagAndAlert("latency=" + ping + "ms mean=" + (int) mean + "ms deviations=" + z)) {
                player.mitigateDamage();
            }
        } else if (isTickPacketIncludingNonMovement(event.getPacketType()) && receipt != lastBaselineReceipt
                && (now - lastAttack > 1000 || histogram.getSize() < 24)) {
            lastBaselineReceipt = receipt;
            histogram.addLatency(ping);
        }
    }

    static final class Evidence {
        private int receipt;
        private long lastSample;
        private double score;

        boolean add(int receipt, long now, double weight) {
            if (receipt == this.receipt) return false;
            this.receipt = receipt;
            if (now - lastSample > 7500) score = 0;
            lastSample = now;
            score = weight > 0 ? score + weight : Math.max(0, score - 1);
            if (score < 3) return false;
            score -= 3;
            return true;
        }
    }
}
