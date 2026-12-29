package cc.watchneko.checks.impl.pingspoof;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;

@CheckData(
        name = "PingSpoofA",
        description = "Detects spoofed keepalive ping vs transaction ping"
)
public final class PingSpoofA extends Check implements PacketCheck {
    private boolean kReceived;
    private boolean suspicious;

    public PingSpoofA(final PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPlayer() == null) {
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.KEEP_ALIVE) {
            this.suspicious = Math.abs(player.getKeepAlivePing() - player.getTransactionPing()) > 150L;
            this.kReceived = true;
            return;
        }

        if (isTickPacket(event.getPacketType()) && this.kReceived) {
            if (!this.suspicious || player.getKeepAlivePing() <= player.getTransactionPing() + 200L) {
                this.violations = Math.max(this.violations - 0.25, 0.0);
            } else if (this.violations + 1.0 >= 6.0) {
                if (flagAndAlert("diff: " + Math.abs(player.getKeepAlivePing() - player.getTransactionPing()) +
                        "\nTransactionPing: " + player.getTransactionPing() +
                        "\nKeepAlivePing: " + player.getKeepAlivePing())) {
                    player.mitigateDamage();
                }
            } else {
                this.violations += 1.0;
            }

            this.kReceived = false;
        }
    }
}
