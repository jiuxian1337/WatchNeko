package cc.watchneko.checks.impl.movement;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PostPredictionCheck;
import cc.watchneko.platform.api.Platform;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;

@CheckData(name = "NoSlowA (Prediction)", configName = "NoSlowA", description = "Was not slowed while using an item", setback = 0)
public class NoSlowA extends Check implements PostPredictionCheck {
    // The player sends that they switched items the next tick if they switch from an item that can be used
    // to another item that can be used.  What the fuck mojang.  Affects 1.8 (and most likely 1.7) clients.
    public boolean didSlotChangeLastTick = false;
    double offsetToFlag;
    double bestOffset = 1;
    double bufferThreshold = 2;
    double bufferDecay = 0.2;

    public NoSlowA(PlayerData player) {
        super(player);
    }

    @Override
    public void onPredictionComplete(final PredictionComplete predictionComplete) {
        double offset = bestOffset;
        bestOffset = 1;
        if (!predictionComplete.isChecked() || player.getSetbackTeleportUtil().blockOffsets) return;

        // If the player was using an item for certain, and their predicted velocity had a flipped item
        if (player.packetStateData.isSlowedByUsingItem()) {
            // 1.8 users are not slowed the first tick they use an item, strangely
            if (player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8) && didSlotChangeLastTick) {
                didSlotChangeLastTick = false;
                return;
            }

            if (buffer >= bufferThreshold) {
                InteractionHand hand = player.packetStateData.itemInUseHand;
                ItemStack spigotItem = player.platformPlayer == null || WatchNekoAPI.INSTANCE.getPlatform() == Platform.FOLIA
                        ? null
                        : (hand == InteractionHand.OFF_HAND ? player.platformPlayer.getInventory().getItemInOffHand() : player.platformPlayer.getInventory().getItemInHand());
                ItemStack grimItem = player.inventory.getItemInHand(hand);
                if (flagAndAlertWithSetback("bo=" + offset + ", si=" + spigotItem + ", gi=" + grimItem)) {
                    player.mitigateDamage();
                    buffer = 1;
                }
            }

            if (offset > offsetToFlag) {
                buffer++;
            } else {
                reward();
                buffer = Math.max(0, buffer - bufferDecay);
            }
        } else {
            buffer = 0;
        }
    }

    public void handlePredictionAnalysis(double offset) {
        bestOffset = Math.min(bestOffset, offset);
    }

    @Override
    public void onReload(ConfigManager config) {
        offsetToFlag = config.getDoubleElse(getConfigName() + ".threshold", 0.001);
        bufferThreshold = config.getDoubleElse(getConfigName() + ".buffer-threshold", 2);
        bufferDecay = config.getDoubleElse(getConfigName() + ".buffer-decay", 0.2);
    }
}
