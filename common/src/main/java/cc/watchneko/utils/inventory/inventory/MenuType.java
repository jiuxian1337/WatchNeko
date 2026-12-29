package cc.watchneko.utils.inventory.inventory;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.inventory.Inventory;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
@Getter
public enum MenuType {
    GENERIC_9x1(0),
    GENERIC_9x2(1),
    GENERIC_9x3(2),
    GENERIC_9x4(3),
    GENERIC_9x5(4),
    GENERIC_9x6(5),
    GENERIC_3x3(6),
    CRAFTER_3x3(7), // only in versions 1.20.3 & greater
    ANVIL(8),
    BEACON(9),
    BLAST_FURNACE(10),
    BREWING_STAND(11),
    CRAFTING(12),
    ENCHANTMENT(13),
    FURNACE(14),
    GRINDSTONE(15),
    HOPPER(16),
    LECTERN(17),
    LOOM(18),
    MERCHANT(19),
    SHULKER_BOX(20),
    SMITHING(21),
    SMOKER(22),
    CARTOGRAPHY_TABLE(23),
    STONECUTTER(24),
    UNKNOWN(-1);

    private static final MenuType[] MENU_BY_ID_ARRAY;

    static {
        MenuType[] menuTypes = MenuType.values();
        int menuIdLimit = menuTypes.length - 1; // Don't iterate the UNKNOWN menu type

        MENU_BY_ID_ARRAY = new MenuType[menuIdLimit];

        System.arraycopy(menuTypes, 0, MENU_BY_ID_ARRAY, 0, menuIdLimit);
    }

    private final int id;

    public static MenuType getMenuType(int id) {
        if (id < 0) {
            return UNKNOWN;
        }

        ServerVersion version = PacketEvents.getAPI().getServerManager().getVersion();
        // versions under 1.20.3 lack CRAFTER_3x3 (7)
        if (version.isOlderThan(ServerVersion.V_1_20_3) && id >= 7) {
            id++;
        }
        // versions under 1.16 also lack SMITHING (21)
        if (version.isOlderThan(ServerVersion.V_1_16) && id >= 21) {
            id++;
        }

        if (id >= MENU_BY_ID_ARRAY.length) {
            return UNKNOWN;
        }

        return MENU_BY_ID_ARRAY[id];
    }

    public static AbstractContainerMenu getMenuFromID(PlayerData player, Inventory playerInventory, MenuType type) {
        return switch (type) {
            case GENERIC_9x1, GENERIC_9x2, GENERIC_9x3, GENERIC_9x4, GENERIC_9x5, GENERIC_9x6 ->
                    new BasicInventoryMenu(player, playerInventory, type.getId() + 1);
            case SHULKER_BOX -> new BasicInventoryMenu(player, playerInventory, 3);
            case GENERIC_3x3 -> new DispenserMenu(player, playerInventory);
            case HOPPER -> new HopperMenu(player, playerInventory);
            default -> new NotImplementedMenu(player, playerInventory);
        };
    }

    public static AbstractContainerMenu getMenuFromString(PlayerData player, Inventory inventory, String legacyType, int slots, int horse) {
        return switch (legacyType) {
            case "minecraft:chest", "minecraft:container" ->
                    new BasicInventoryMenu(player, inventory, slots / 9);
            case "minecraft:dispenser", "minecraft:dropper" -> new DispenserMenu(player, inventory);
            case "minecraft:hopper" -> new HopperMenu(player, inventory);
            case "minecraft:shulker_box" -> new BasicInventoryMenu(player, inventory, 3);
            default -> // Villager menu
                    new NotImplementedMenu(player, inventory);
        };
    }

}
