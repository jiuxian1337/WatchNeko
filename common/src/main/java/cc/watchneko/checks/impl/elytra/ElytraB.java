package cc.watchneko.checks.impl.elytra;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PostPredictionCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerInput;

@CheckData(name = "ElytraB", description = "Requested gliding without jump input across a confirmed client tick", experimental = true)
public class ElytraB extends Check implements PostPredictionCheck {
    private boolean tickObserved;
    private boolean requestedGlide;
    private boolean sawJump;
    private long teleport;

    public ElytraB(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || !player.supportsEndTick() || event.isCancelled()
                || player.getClientVersion() != event.getServerVersion().toClientVersion()
                || player.gamemode == GameMode.SPECTATOR || player.inVehicle()
                || teleport != player.lastServerTeleport || player.packetStateData.lastPacketWasTeleport) {
            tickObserved = requestedGlide = sawJump = false;
            teleport = player.lastServerTeleport;
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END) {
            boolean jumping = player.packetStateData.knownInput.jump();
            if (tickObserved && requestedGlide && !sawJump && !jumping) {
                flagAndAlert("no jump input across client tick");
            }
            tickObserved = true;
            requestedGlide = false;
            sawJump = jumping;
        } else if (event.getPacketType() == PacketType.Play.Client.PLAYER_INPUT) {
            sawJump |= new WrapperPlayClientPlayerInput(event).isJump();
        } else if (event.getPacketType() == PacketType.Play.Client.ENTITY_ACTION
                && new WrapperPlayClientEntityAction(event).getAction() == WrapperPlayClientEntityAction.Action.START_FLYING_WITH_ELYTRA) {
            requestedGlide = true;
        }
    }
}
