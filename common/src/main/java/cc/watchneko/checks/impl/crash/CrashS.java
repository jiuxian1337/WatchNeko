package cc.watchneko.checks.impl.crash;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.latency.CompensatedOpenWindow;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.item.HashedStack;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;

import java.util.Map;
import java.util.Optional;

@CheckData(name = "CrashS", description = "Window slot and component patch limits", experimental = true, setback = -1)
public final class CrashS extends ExperimentalCrashCheck {
    private int maxChangedSlots;
    private int maxHashedComponents;

    public CrashS(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        maxChangedSlots = setting(config, "max-changed-slots", 128, 8192);
        maxHashedComponents = setting(config, "max-hashed-components-per-stack", 128, 4096);
    }

    @Override
    void checkPacket(PacketReceiveEvent event) {
        if (event.getPacketType() != PacketType.Play.Client.CLICK_WINDOW) return;
        var click = new WrapperPlayClientClickWindow(event);
        int windowId = click.getWindowId();
        int slotCount = knownSlotCount(windowId, event.getServerVersion());
        if (windowId < 0 || !validClickSlot(click.getSlot(), slotCount)) {
            reject(event, "inventory-click-slot");
            return;
        }

        Map<Integer, Optional<HashedStack>> hashed = click.getHashedSlots();
        Map<Integer, ?> changedSlots = hashed != null ? hashed : click.getSlots().orElse(null);
        if (changedSlots == null) return;
        if (changedSlots.size() > maxChangedSlots) {
            restrict(event, "inventory-slot-budget");
            return;
        }
        if (!validChanges(changedSlots, slotCount)) {
            reject(event, "inventory-slot-changes");
            return;
        }
        if (hashed != null && (exceedsComponentLimit(click.getCarriedHashedStack().orElse(null))
                || hashed.values().stream().anyMatch(stack -> exceedsComponentLimit(stack.orElse(null))))) {
            restrict(event, "inventory-hashed-components-budget");
        }
    }

    static boolean validClickSlot(int slot, int count) {
        return slot == -999 || slot == -1 || slot >= 0 && (count < 0 || slot < count);
    }

    private static boolean validChanges(Map<Integer, ?> slots, int count) {
        for (int slot : slots.keySet()) {
            if (slot < 0 || count >= 0 && slot >= count) return false;
        }
        return true;
    }

    private boolean exceedsComponentLimit(HashedStack stack) {
        if (stack == null) return false;
        var patch = stack.getComponents();
        return (long) patch.getAddedComponents().size() + patch.getRemovedComponents().size() > maxHashedComponents;
    }

    private int knownSlotCount(int windowId, ServerVersion serverVersion) {
        if (player.getClientVersion() != serverVersion.toClientVersion()) return -1;
        if (windowId == CompensatedOpenWindow.PLAYER_INVENTORY) {
            return serverVersion.isOlderThan(ServerVersion.V_1_9) ? 45 : 46;
        }
        return player.openWindow.getContainerSlotCount(windowId);
    }
}
