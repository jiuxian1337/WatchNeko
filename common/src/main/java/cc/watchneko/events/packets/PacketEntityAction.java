package cc.watchneko.events.packets;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.impl.elytra.ElytraA;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;

public class PacketEntityAction extends PacketListenerAbstract {

    public PacketEntityAction() {
        super(PacketListenerPriority.LOW);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.ENTITY_ACTION) {
            WrapperPlayClientEntityAction action = new WrapperPlayClientEntityAction(event);
            PlayerData player = WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());

            if (player == null || player.packetStateData.preViaMovementInput) return;

            switch (action.getAction()) {
                case START_SPRINTING:
                    player.isSprinting = true;
                    player.uncertaintyHandler.lastSprintChange.reset();
                    player.uncertaintyHandler.sprintAttributeDesynced = false;
                    player.uncertaintyHandler.sprintAttributeCanRefresh = false;
                    player.uncertaintyHandler.sprintRefreshProbeTicks = 0;
                    break;
                case STOP_SPRINTING:
                    player.isSprinting = false;
                    player.uncertaintyHandler.lastSprintChange.reset();
                    player.uncertaintyHandler.sprintAttributeDesynced = false;
                    player.uncertaintyHandler.sprintAttributeCanRefresh = false;
                    player.uncertaintyHandler.sprintRefreshProbeTicks = 0;
                    break;
                case START_SNEAKING:
                    player.isSneaking = true;
                    break;
                case STOP_SNEAKING:
                    player.isSneaking = false;
                    break;
                case START_FLYING_WITH_ELYTRA:
                    // Starting fall flying is server sided on 1.14 and below
                    if (player.getClientVersion().isOlderThan(ClientVersion.V_1_15)) return;
                    player.checkManager.getPostPredictionCheck(ElytraA.class).onStartGliding(event);

                    // A metadata update can confirm a request made during a ground or equipment transition.
                    if (!event.isCancelled() && !player.onGround && player.canGlide()) {
                        player.isGliding = true;
                        player.pointThreeEstimator.updatePlayerGliding();
                    }
                    break;
                case START_JUMPING_WITH_HORSE:
                    int jumpBoost = action.getJumpBoost();
                    if (jumpBoost < 0) jumpBoost = 0;
                    if (jumpBoost >= 90) {
                        player.vehicleData.nextHorseJump = 1;
                    } else {
                        player.vehicleData.nextHorseJump = 0.4F + 0.4F * jumpBoost / 90.0F;
                    }
                    break;
            }
        }
    }
}
