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
    private int lastBaselineReceipt;
    private long lastAttack;

    private int recentReceipt;
    private long recentReceivedAt;
    private int recentPrevious;
    private int recentLatest;
    private int recentFloor;

    private int evidenceReceipt;
    private long lastSample;
    private double score;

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

        boolean attack = CombatPackets.attackTarget(event) >= 0 && player.gamemode != GameMode.CREATIVE
                && player.gamemode != GameMode.SPECTATOR && !player.inVehicle();
        if (!attack && !isTickPacketIncludingNonMovement(event.getPacketType())) return;
        if (now - player.lastTransReceived > Math.max(250L, ping * 2L)) return;

        // Keep the idle distribution independent of attacks. Two preceding receipts at the
        // new level distinguish a sustained latency increase from isolated attack spikes.
        if (recentReceipt != receipt) {
            if (player.lastTransReceived - recentReceivedAt > 1000) recentLatest = 0;
            recentFloor = Math.min(recentPrevious, recentLatest);
            recentPrevious = recentLatest;
            recentLatest = ping;
            recentReceipt = receipt;
            recentReceivedAt = player.lastTransReceived;
        }

        if (attack) {
            lastAttack = now;
            if (histogram.getSize() < 24 || receipt == evidenceReceipt) return;
            evidenceReceipt = receipt;
            double mean = histogram.mean();
            double deviation = histogram.biasedStdDev(300);
            double baseline = Math.max(mean, recentFloor);
            double z = (ping - baseline) / deviation;
            double weight = ping > 100 && histogram.upperTailProbability(ping) <= 0.05 && z >= 3.5
                    ? (z > 4.5 ? 1.0 : 0.5) : 0;
            if (now - lastSample > 7500) score = 0;
            lastSample = now;
            score = weight > 0 ? score + weight : Math.max(0, score - 1);
            if (score >= 3) {
                score -= 3;
                if (flagAndAlert("latency=" + ping + "ms mean=" + (int) mean
                        + "ms baseline=" + (int) baseline + "ms deviations=" + z)) {
                    player.mitigateDamage();
                }
            }
        } else if (receipt != lastBaselineReceipt && (now - lastAttack > 1000 || histogram.getSize() < 24)) {
            lastBaselineReceipt = receipt;
            histogram.addLatency(ping);
        }
    }
}
