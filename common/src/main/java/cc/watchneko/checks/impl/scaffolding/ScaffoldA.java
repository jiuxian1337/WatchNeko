package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;


@CheckData(
        name = "ScaffoldA",
        description = "GodBridge/KeepY scaffold analysis"
)
public final class ScaffoldA extends ScaffoldCheck {
    private static final long DRAG_CLICK_INTERVAL_MS = 50L;

    private long lastPlacementPacketAt;
    private double dragClick;

    public ScaffoldA(PlayerData player) {
        super(player);
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    @Override
    public void onBlockPlace(final BlockPlace place) {
        if (!isDetectionEnabled() || place.isCancelled() || !place.isBlock || !place.hasPlacementPosition()
                || place.replaceClicked || place.position.y >= player.y || player.serverTickFrozen) {
            return;
        }

        final BlockFace face = place.getFace();
        double tickScale = 20.0 / Math.max(1.0F, player.serverTickRate);

        if (!continuesBridge(place, WatchNekoAPI.INSTANCE.getTickManager().currentTick)
                || now() - lastPlacementPacketAt > (player.onGround ? 500 : 2000) * tickScale) {
            buffer = 0;
        }

        boolean keepY = face != BlockFace.UP && face != BlockFace.DOWN;
        if (keepY) {
            var input = getInferredInput(player);
            if (input != null && input.getZ() < 0 && (!player.isSneaking && dragClick < 2 || !player.onGround)) {
                buffer++;
            } else {
                buffer = Math.max(0, buffer - 1);
            }
        } else {
            buffer = 0;
        }

        if (buffer >= 4) {
            if (flagAndAlert("dc=" + dragClick + "\nb=" + buffer + "\nface=" + face)) {
                if (shouldCancel()) {
                    cancel();
                    player.mitigateDamage();
                    place.resync();
                }
                buffer = 1;
            }
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            long currentNow = now();
            if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_9)
                    && new WrapperPlayClientPlayerBlockPlacement(event).getHand() == InteractionHand.OFF_HAND
                    && currentNow - lastPlacementPacketAt <= 10) {
                return;
            }
            long dragIntervalMs = Math.round(DRAG_CLICK_INTERVAL_MS * (20.0 / Math.max(1.0F, player.serverTickRate)));
            if ((currentNow - lastPlacementPacketAt) > dragIntervalMs) {
                dragClick = Math.max(0.0, dragClick - 1.0);
            } else {
                dragClick = Math.min(20.0, dragClick + 1.0);
            }
            lastPlacementPacketAt = currentNow;
        }
    }

}
