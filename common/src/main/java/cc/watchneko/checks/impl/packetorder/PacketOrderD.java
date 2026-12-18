package cc.watchneko.checks.impl.packetorder;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity.InteractAction;

@CheckData(name = "PacketOrderD", experimental = true)
public class PacketOrderD extends Check implements PacketCheck {
    private boolean sentMainhand;
    private int requiredEntity;
    private boolean requiredSneaking;
    private boolean uncertainInteraction;
    private long lastTeleport;

    public PacketOrderD(final PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (isTickPacket(event.getPacketType()) || player.packetStateData.lastPacketWasTeleport
                || lastTeleport != player.lastServerTeleport || player.gamemode == GameMode.SPECTATOR) {
            sentMainhand = false;
            uncertainInteraction = false;
            lastTeleport = player.lastServerTeleport;
        }
        if (event.isCancelled() && event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            uncertainInteraction = true;
        }
        if (!event.isCancelled() && player.gamemode != GameMode.SPECTATOR
                && !uncertainInteraction
                && event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY
                && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_9)
                && player.getClientVersion() == event.getServerVersion().toClientVersion()) {
            final WrapperPlayClientInteractEntity packet = new WrapperPlayClientInteractEntity(event);
            InteractAction action = packet.getAction();
            if (action != InteractAction.ATTACK) {
                final boolean sneaking = packet.isSneaking().orElse(false);
                final int entity = packet.getEntityId();

                if (packet.getHand() == InteractionHand.OFF_HAND) {
                    // From 26.1 the client may skip the main-hand interact before the off-hand one.
                    if (action == InteractAction.INTERACT
                            || player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_26_1)) {
                        if (!sentMainhand) {
                            if (flagAndAlert("Skipped Mainhand") && shouldModifyPackets()) {
                                event.setCancelled(true);
                                player.onPacketCancel();
                            }
                        }
                        sentMainhand = false;
                    } else if (sentMainhand && (sneaking != requiredSneaking || entity != requiredEntity)) {
                        String verbose = "requiredEntity=" + requiredEntity + ", entity=" + entity
                                + ", requiredSneaking=" + requiredSneaking + ", sneaking=" + sneaking;
                        if (flagAndAlert(verbose) && shouldModifyPackets()) {
                            event.setCancelled(true);
                            player.onPacketCancel();
                        }
                    }
                } else {
                    requiredEntity = entity;
                    requiredSneaking = sneaking;
                    sentMainhand = true;
                }
            }
        }
    }
}
