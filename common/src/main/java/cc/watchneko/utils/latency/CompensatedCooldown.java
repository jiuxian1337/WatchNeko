package cc.watchneko.utils.latency;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.type.PositionCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.PositionUpdate;
import cc.watchneko.utils.data.CooldownData;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemUseCooldown;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.resources.ResourceLocation;

import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

// Applies a cooldown period to all items with the given type. Used by the Notchian server with enderpearls.
// This packet should be sent when the cooldown starts and also when the cooldown ends (to compensate for lag),
// although the client will end the cooldown automatically. Can be applied to any item,
// note that interactions still get sent to the server with the item but the client does not play the animation
// nor attempt to predict results (i.e block placing).
public class CompensatedCooldown extends Check implements PositionCheck {

    private final ConcurrentHashMap<ResourceLocation, CooldownData> itemCooldownMap = new ConcurrentHashMap<>();

    public CompensatedCooldown(PlayerData playerData) {
        super(playerData);
    }

    @Override
    public void onPositionUpdate(final PositionUpdate positionUpdate) {
        for (Iterator<Map.Entry<ResourceLocation, CooldownData>> it = itemCooldownMap.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<ResourceLocation, CooldownData> entry = it.next();

            // Only tick if we have known that this packet has arrived
            if (entry.getValue().getTransaction() < player.lastTransactionReceived.get()) {
                entry.getValue().tick();
            }

            // The client will automatically remove cooldowns after enough time
            if (entry.getValue().getTicksRemaining() <= 0
                    || (player.canSkipTicks() && player.getPlayerClockAtLeast() >= entry.getValue().getExpiresAtNanos())) {
                it.remove();
            }
        }
    }

    // all the same to us... having a cooldown or not having one
    public boolean hasItem(ItemStack item) {
        // 1.21.2+ uses this stupid logic of cooldown groups
        ResourceLocation key = item.getType().getName();
        if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_21_2)) {
            ItemUseCooldown cooldown = item.getComponentOr(ComponentTypes.USE_COOLDOWN, null);
            if (cooldown != null) {
                final Optional<ResourceLocation> cooldownGroup = cooldown.getCooldownGroup();
                // If the cooldown group is present, it uses that.
                // Otherwise, it uses the id of the item.
                if (cooldownGroup.isPresent()) {
                    key = cooldownGroup.get();
                }
            }
        }

        CooldownData data = itemCooldownMap.get(key);
        if (data == null) return false;
        if (player.canSkipTicks() && player.getPlayerClockAtLeast() >= data.getExpiresAtNanos()) {
            itemCooldownMap.remove(key, data);
            return false;
        }
        return true;
    }

    // Yes, new cooldowns overwrite old ones, we don't have to check for an existing cooldown
    public void addCooldown(ResourceLocation location, int cooldown, int transaction) {
        addCooldown(location, cooldown, transaction, player.getPlayerClockAtLeast());
    }

    public void addCooldown(ResourceLocation location, int cooldown, int transaction, long startClockNanos) {
        if (cooldown <= 0) {
            removeCooldown(location);
            return;
        }

        itemCooldownMap.put(location, new CooldownData(cooldown, transaction, startClockNanos + cooldown * 50_000_000L));
    }

    public void removeCooldown(ResourceLocation location) {
        itemCooldownMap.remove(location);
    }
}
