package cc.watchneko.checks.impl.elytra;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PostPredictionCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;

@CheckData(name = "ElytraF", description = "Requested gliding while grounded on confirmed movement", experimental = true)
public class ElytraF extends Check implements PostPredictionCheck {
    private boolean requestedGlide;

    public ElytraF(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (isTickPacket(event.getPacketType()) || player.packetStateData.lastPacketWasTeleport) {
            requestedGlide = false;
        } else if (!event.isCancelled() && isDetectionEnabled()
                && player.getClientVersion().isNewerThan(ClientVersion.V_1_8)
                && event.getPacketType() == PacketType.Play.Client.ENTITY_ACTION
                && new WrapperPlayClientEntityAction(event).getAction() == WrapperPlayClientEntityAction.Action.START_FLYING_WITH_ELYTRA) {
            requestedGlide = true;
        }
    }

    @Override
    public void onPredictionComplete(PredictionComplete predictionComplete) {
        if (requestedGlide && predictionComplete.isChecked() && !predictionComplete.getData().isTeleport()
                && predictionComplete.getData().isOnGround() && player.onGround && player.lastOnGround) {
            flagAndAlert("still grounded on confirmed movement");
        }
        requestedGlide = false;
    }
}
