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
    private final RecentLatency recent = new RecentLatency();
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

        boolean attack = CombatPackets.attackTarget(event) >= 0 && player.gamemode != GameMode.CREATIVE
                && player.gamemode != GameMode.SPECTATOR && !player.inVehicle();
        if (!attack && !isTickPacketIncludingNonMovement(event.getPacketType())) return;
        if (now - player.lastTransReceived > Math.max(250L, ping * 2L)) return;
        recent.observe(receipt, player.lastTransReceived, ping);
        if (attack) {
            lastAttack = now;
            if (histogram.getSize() < 24) return;
            double mean = histogram.mean();
            double deviation = histogram.biasedStdDev(300);
            double baseline = Math.max(mean, recent.floor());
            double z = (ping - baseline) / deviation;
            double weight = ping > 100 && histogram.upperTailProbability(ping) <= 0.05 && z >= 3.5
                    ? (z > 4.5 ? 1.0 : 0.5) : 0;
            if (evidence.add(receipt, now, weight)
                    && flagAndAlert("latency=" + ping + "ms mean=" + (int) mean
                    + "ms baseline=" + (int) baseline + "ms deviations=" + z)) {
                player.mitigateDamage();
            }
        } else if (receipt != lastBaselineReceipt && (now - lastAttack > 1000 || histogram.getSize() < 24)) {
            lastBaselineReceipt = receipt;
            histogram.addLatency(ping);
        }
    }

    // Keep the idle distribution independent of attacks. Two preceding receipts at the
    // new level distinguish a sustained latency increase from isolated attack spikes.
    private static final class RecentLatency {
        private int receipt;
        private long receivedAt;
        private int previous;
        private int latest;
        private int floor;

        void observe(int receipt, long receivedAt, int ping) {
            if (this.receipt == receipt) return;
            if (receivedAt - this.receivedAt > 1000) latest = 0;
            floor = Math.min(previous, latest);
            previous = latest;
            latest = ping;
            this.receipt = receipt;
            this.receivedAt = receivedAt;
        }

        int floor() {
            return floor;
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
