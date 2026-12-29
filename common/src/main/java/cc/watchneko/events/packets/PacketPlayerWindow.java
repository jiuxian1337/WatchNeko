package cc.watchneko.events.packets;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.inventory.inventory.MenuType;
import cc.watchneko.utils.latency.CompensatedOpenWindow;
import cc.watchneko.utils.latency.CompensatedOpenWindow.ServerChange;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClientStatus;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClientStatus.Action;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientCloseWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenHorseWindow;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenWindow;

public class PacketPlayerWindow extends PacketListenerAbstract {

    public PacketPlayerWindow() {
        super(PacketListenerPriority.LOWEST);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        var type = event.getPacketType();
        boolean flying = WrapperPlayClientPlayerFlying.isFlying(type);
        if (!flying && type != PacketType.Play.Client.CLIENT_STATUS
                && type != PacketType.Play.Client.CLICK_WINDOW && type != PacketType.Play.Client.CLOSE_WINDOW) return;

        PlayerData player = WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());
        if (player == null) return;

        if (flying) {
            if (!event.isCancelled() && isNearNetherPortal(player)) {
                player.openWindow.mayHaveClosed();
            }
        } else if (type == PacketType.Play.Client.CLIENT_STATUS) {
            if (new WrapperPlayClientClientStatus(event).getAction() == Action.OPEN_INVENTORY_ACHIEVEMENT) {
                player.openWindow.onPlayerInventoryOpened();
            }
        } else if (type == PacketType.Play.Client.CLICK_WINDOW) {
            if (event.isCancelled()) return;
            var click = new WrapperPlayClientClickWindow(event);
            int windowId = click.getWindowId();
            if (windowId == CompensatedOpenWindow.PLAYER_INVENTORY && canOpenInventoryWithoutStatus(player)) {
                player.openWindow.onPlayerInventoryOpened();
            } else {
                player.openWindow.onContainerClick(windowId);
            }
        } else {
            int windowId = new WrapperPlayClientCloseWindow(event).getWindowId();
            player.openWindow.onClientClose(windowId);
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        var type = event.getPacketType();
        if (event.isCancelled()) return;
        boolean closesScreen = type == PacketType.Play.Server.CLOSE_WINDOW
                || type == PacketType.Play.Server.RESPAWN
                || type == PacketType.Play.Server.OPEN_BOOK
                || type == PacketType.Play.Server.OPEN_SIGN_EDITOR
                || type == PacketType.Play.Server.CONFIGURATION_START
                || (type == PacketType.Play.Server.CHANGE_GAME_STATE
                && new WrapperPlayServerChangeGameState(event).getReason() == WrapperPlayServerChangeGameState.Reason.WIN_GAME);
        if (!closesScreen && type != PacketType.Play.Server.OPEN_WINDOW && type != PacketType.Play.Server.OPEN_HORSE_WINDOW) {
            return;
        }

        PlayerData player = WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());
        if (player == null) return;

        if (type == PacketType.Play.Server.CONFIGURATION_START) {
            ServerChange change = player.openWindow.serverClose();
            event.getTasksAfterSend().add(() -> {
                if (!event.isCancelled()) {
                    player.openWindow.confirm(change);
                }
            });
            return;
        }

        ServerChange change;
        int slotCount = -1;
        if (type == PacketType.Play.Server.OPEN_WINDOW) {
            var open = new WrapperPlayServerOpenWindow(event);
            if (open.getContainerId() < 0) return;
            boolean legacyBeacon = player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8)
                    && ("minecraft:beacon".equals(open.getLegacyType()) || open.getType() == 8);
            change = player.openWindow.serverOpen(open.getContainerId(), legacyBeacon || isNearNetherPortal(player));
            slotCount = slotCount(open, event.getServerVersion());
        } else if (type == PacketType.Play.Server.OPEN_HORSE_WINDOW) {
            int windowId = new WrapperPlayServerOpenHorseWindow(event).getWindowId();
            if (windowId < 0) return;
            change = player.openWindow.serverOpen(windowId, false);
        } else {
            change = player.openWindow.serverClose();
        }

        trackServerChange(event, player, change, slotCount);
    }

    private void trackServerChange(PacketSendEvent event, PlayerData player, ServerChange change,
                                   int originalSlotCount) {
        int previousTransaction = player.lastTransactionSent.get();
        player.sendTransaction();
        int leadingTransaction = player.lastTransactionSent.get();
        boolean hasLeadingTransaction = leadingTransaction != previousTransaction;
        if (hasLeadingTransaction) {
            player.latencyUtils.addRealTimeTask(leadingTransaction, () -> {
                if (!event.isCancelled()) {
                    player.openWindow.mayHaveApplied(change);
                }
            });
        }

        event.getTasksAfterSend().add(() -> {
            if (event.isCancelled()) return;
            int slotCount = sentSlotCount(event, change, originalSlotCount);
            if (!hasLeadingTransaction) {
                player.openWindow.mayHaveApplied(change);
            }
            // If this send is suppressed, the next transaction sent after the window can still prove it.
            int nextTransaction = player.lastTransactionSent.get() + 1;
            player.sendTransaction();
            int proof = Math.max(nextTransaction, player.lastTransactionSent.get());
            player.latencyUtils.addRealTimeTask(proof, () -> player.openWindow.confirm(change, slotCount));
        });
    }

    private static int sentSlotCount(PacketSendEvent event, ServerChange change, int originalSlotCount) {
        if (!event.needsReEncode()) return originalSlotCount;
        if (!(event.getLastUsedWrapper() instanceof WrapperPlayServerOpenWindow written)
                || written.getContainerId() != change.windowId()) return -1;
        return slotCount(written, event.getServerVersion());
    }

    private static int slotCount(WrapperPlayServerOpenWindow open, ServerVersion version) {
        int menuSlots;
        if (version.isOlderThan(ServerVersion.V_1_14)) {
            String type = open.getLegacyType();
            if (type == null) return -1;
            menuSlots = switch (type) {
                case "minecraft:chest", "minecraft:container" -> open.getLegacySlots() / 9 * 9;
                case "minecraft:dispenser", "minecraft:dropper" -> 9;
                case "minecraft:hopper", "minecraft:brewing_stand" -> 5;
                case "minecraft:shulker_box" -> 27;
                case "minecraft:crafting_table" -> 10;
                case "minecraft:anvil", "minecraft:furnace", "minecraft:villager" -> 3;
                case "minecraft:enchanting_table" -> 2;
                case "minecraft:beacon" -> 1;
                default -> 0;
            };
        } else {
            MenuType type = MenuType.getMenuType(open.getType());
            menuSlots = switch (type) {
                case GENERIC_9x1, GENERIC_9x2, GENERIC_9x3, GENERIC_9x4, GENERIC_9x5, GENERIC_9x6 -> 9 * (type.getId() + 1);
                case GENERIC_3x3, CRAFTER_3x3 -> 9;
                case HOPPER, BREWING_STAND -> 5;
                case SHULKER_BOX -> 27;
                case CRAFTING -> 10;
                case LOOM -> 4;
                case ANVIL, BLAST_FURNACE, FURNACE, GRINDSTONE, MERCHANT, SMOKER, CARTOGRAPHY_TABLE -> 3;
                case SMITHING -> version.isNewerThanOrEquals(ServerVersion.V_1_20) ? 4 : 3;
                case ENCHANTMENT, STONECUTTER -> 2;
                case BEACON, LECTERN -> 1;
                default -> 0;
            };
        }
        return menuSlots > 0 ? menuSlots + 36 : -1;
    }

    private boolean canOpenInventoryWithoutStatus(PlayerData player) {
        return player.getClientVersion().isNewerThan(ClientVersion.V_1_8)
                || PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_9);
    }

    private boolean isNearNetherPortal(PlayerData player) {
        if (player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_12_1) &&
                player.pointThreeEstimator.isNearNetherPortal) {
            return !player.compensatedEntities.self.inVehicle() && player.compensatedEntities.self.passengers.isEmpty();
        }
        return false;
    }
}
