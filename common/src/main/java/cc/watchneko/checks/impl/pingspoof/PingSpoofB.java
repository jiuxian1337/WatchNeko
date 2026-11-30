package cc.watchneko.checks.impl.pingspoof;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;

@CheckData(name = "PingSpoofB", description = "combat vs idle transaction ping discrepancy", decay = 0.05)
public final class PingSpoofB extends Check implements PacketCheck {
    // Rolling averages for transaction ping
    private static final int SAMPLE_SIZE = 256;

    private long generalSum, combatSum;
    private long generalCount, combatCount;
    private long shortSum, shortCount;
    private long lastShortReset;
    private long lastKeepAlive;
    private long lastCombatSample;
    private int lastCombatReceipt;
    private int lastGeneralReceipt;

    public PingSpoofB(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || event.isCancelled()) return;
        long now = System.currentTimeMillis();
        if (event.getPacketType() == PacketType.Play.Client.KEEP_ALIVE) {
            lastKeepAlive = now;
            return;
        }
        int receipt = player.getLastTransactionReceived();
        if (CombatPackets.attackTarget(event) >= 0) {
            if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR || player.inVehicle())
                return;

            int transPing = player.getTransactionPing();
            if (transPing <= 0 || receipt == lastCombatReceipt
                    || now - player.lastTransReceived > Math.max(250L, transPing * 2L)) return;
            lastCombatReceipt = receipt;
            if (now - lastCombatSample > 4000) {
                buffer = 0;
                combatSum = 0;
                combatCount = 0;
            }
            lastCombatSample = now;

            // Add to combat average
            addToCombat(transPing);

            // Protection 3 from Intave: combat vs general latency discrepancy
            long generalAvg = generalCount > 0 ? generalSum / generalCount : transPing;
            long combatAvg = combatCount > 0 ? combatSum / combatCount : transPing;
            long shortAvg = shortCount > 0 ? shortSum / shortCount : transPing;

            long discrepancy = combatAvg - generalAvg;

            // Intave: entityLatencyDiscrepancy > 50 && ticksOverLimit >= 0
            // Intave: Math.abs(general - combat) > 75
            double vlAdded = 0;

            if (discrepancy > 50 && combatCount > 50) {
                vlAdded += 0.5;
                if (discrepancy > 75) vlAdded += 0.5;
                if (discrepancy > 150) vlAdded += 0.5;
            }

            // Short-term vs long-term divergence (Protection 3b: shortTransactionPingAverage vs transactionPingAverage)
            long longAvg = Math.max(generalAvg, combatAvg);
            if (shortAvg > longAvg + 50 && shortCount > 10 && generalCount > 50) {
                vlAdded += 0.5;
            }

            // Transaction ping vs keepalive ping check (supplement to existing PingSpoofA)
            int keepAlivePing = player.getKeepAlivePing();
            if (lastKeepAlive != 0 && now - lastKeepAlive <= 3000 && keepAlivePing > 0
                    && transPing > keepAlivePing + 200 && shortAvg > keepAlivePing + 100) {
                vlAdded += 0.5;
            }

            if (vlAdded > 0) {
                buffer += vlAdded;
                if (buffer >= 1.0 && flagAndAlert(
                        "disc=" + discrepancy + "ms combat=" + combatAvg +
                                "ms general=" + generalAvg + "ms short=" + shortAvg + "ms"
                )) {
                    player.mitigateDamage();
                    buffer = Math.max(0, buffer - 1);
                }
            } else {
                buffer = Math.max(0, buffer - 0.25);
            }

            return;
        }

        if (isFlyingPacket(event) && receipt != lastGeneralReceipt) {
            int transPing = player.getTransactionPing();
            if (transPing <= 0) return;
            lastGeneralReceipt = receipt;

            // Add to general average
            addToGeneral(transPing);

            // Reset short-term average every 4 seconds (Intave pattern)
            if (now - lastShortReset > 4000) {
                shortSum = 0;
                shortCount = 0;
                lastShortReset = now;
            }
            addToShort(transPing);
        }
    }

    private void addToGeneral(long ping) {
        ping = Math.min(ping, 1000);
        generalSum += ping;
        generalCount++;
        if (generalCount > SAMPLE_SIZE) {
            generalSum /= 2;
            generalCount /= 2;
        }
    }

    private void addToCombat(long ping) {
        ping = Math.min(ping, 1000);
        combatSum += ping;
        combatCount++;
        if (combatCount > SAMPLE_SIZE / 2) {
            combatSum /= 2;
            combatCount /= 2;
        }
    }

    private void addToShort(long ping) {
        ping = Math.min(ping, 1000);
        shortSum += ping;
        shortCount++;
        if (shortCount > SAMPLE_SIZE / 4) {
            shortSum /= 2;
            shortCount /= 2;
        }
    }

    private boolean isFlyingPacket(PacketReceiveEvent event) {
        return event.getPacketType() == PacketType.Play.Client.PLAYER_FLYING
                || event.getPacketType() == PacketType.Play.Client.PLAYER_POSITION
                || event.getPacketType() == PacketType.Play.Client.PLAYER_ROTATION
                || event.getPacketType() == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION;
    }

}
