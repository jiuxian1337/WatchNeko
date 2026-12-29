package cc.watchneko.checks.impl.groundspoof;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PostPredictionCheck;
import cc.watchneko.platform.api.Platform;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import cc.watchneko.utils.math.Vector3dm;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.potion.PotionTypes;
import org.bukkit.entity.Player;

@CheckData(name = "NoFallB", setback = 0)
public class NoFallB extends Check implements PostPredictionCheck {

    private double lastFallDistance;
    private boolean ignoreTeleport;

    public NoFallB(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        this.ignoreTeleport = config.getBooleanElse(getConfigName() + ".ignore-teleport", false);
    }

    @Override
    public void onPredictionComplete(PredictionComplete predictionComplete) {
        Player bukkitPlayer = player.bukkitPlayer;
        if (bukkitPlayer == null || WatchNekoAPI.INSTANCE.getPlatform() == Platform.FOLIA
                || !isDetectionEnabled() || !predictionComplete.isChecked()
                || player.getSetbackTeleportUtil().blockOffsets
                || player.inVehicle()
                || player.vehicleData.wasVehicleSwitch
                || player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR
                || player.compensatedEntities.getSlowFallingAmplifier().isPresent()
                || player.compensatedEntities.getPotionLevelForPlayer(PotionTypes.LEVITATION).isPresent()
                || PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_17)
                || player.getClientVersion().isOlderThan(ClientVersion.V_1_17)) {
            lastFallDistance = 0;
            return;
        }

        double previousFallDistance = lastFallDistance;
        float fallDistance = bukkitPlayer.getFallDistance();
        lastFallDistance = fallDistance;
        boolean teleported = predictionComplete.getData().isTeleport() || player.packetStateData.lastPacketWasTeleport
                || player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(0);
        if (teleported && ignoreTeleport) return;

        if (previousFallDistance > 0 && fallDistance == 0
                && !player.lastOnGround && !player.onGround && !player.isClimbing
                && !player.isGliding && !player.isFlying
                && !player.isInBed && !player.isSwimming
                && !player.isRiptidePose && !player.wasTouchingWater
                && !player.wasWasTouchingWater && !player.wasTouchingLava
                && !player.slightlyTouchingLava && !player.slightlyTouchingWater
                && player.stuckSpeedMultiplier.equals(new Vector3dm(1, 1, 1))) {
            if (!teleported && shouldModifyPackets()) {
                bukkitPlayer.setFallDistance((float) previousFallDistance);
                player.fallDistance = previousFallDistance;
                if (predictionComplete.getData().isOnGround()) {
                    player.checkManager.getNoFall().flipPlayerGroundStatus = true;
                }
            }
            if (!teleported) {
                flagAndAlert("lfd=" + previousFallDistance + ", log=" + player.lastOnGround + ", fd=" + fallDistance + ", og=" + player.onGround);
            }
        }
    }
}
