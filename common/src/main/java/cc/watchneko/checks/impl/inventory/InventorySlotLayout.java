package cc.watchneko.checks.impl.inventory;

import cc.watchneko.utils.inventory.inventory.MenuType;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenWindow;

import java.util.Locale;

/**
 * Vanilla GUI slot coordinates in pixels from the menu origin, normalized to 18px slot pitch.
 */
final class InventorySlotLayout {
    private static final int SLOT_PITCH = 18;

    static final InventorySlotLayout GRID_FALLBACK = new InventorySlotLayout(0);

    private static final InventorySlotLayout PLAYER_MODERN = new InventorySlotLayout(46)
            .slot(0, 154, 28)
            .grid(1, 2, 2, 98, 18)
            .grid(5, 1, 4, 8, 8)
            .playerStorage(9, 84)
            .slot(45, 77, 62);

    private static final InventorySlotLayout PLAYER_LEGACY = new InventorySlotLayout(45)
            .slot(0, 144, 36)
            .grid(1, 2, 2, 88, 26)
            .grid(5, 1, 4, 8, 8)
            .playerStorage(9, 84);

    private static final InventorySlotLayout[] CHEST_BY_ROWS = {
            null,
            chest(1),
            chest(2),
            chest(3),
            chest(4),
            chest(5),
            chest(6)
    };

    private static final InventorySlotLayout SHULKER_BOX = new InventorySlotLayout(63)
            .grid(0, 9, 3, 8, 18)
            .playerStorage(27, 84);

    private static final InventorySlotLayout CRAFTING = new InventorySlotLayout(46)
            .slot(0, 124, 35)
            .grid(1, 3, 3, 30, 17)
            .playerStorage(10, 84);

    private static final InventorySlotLayout HOPPER = new InventorySlotLayout(41)
            .grid(0, 5, 1, 44, 20)
            .playerStorage(5, 51);

    private static final InventorySlotLayout FURNACE = new InventorySlotLayout(39)
            .slot(0, 56, 17)
            .slot(1, 56, 53)
            .slot(2, 116, 35)
            .playerStorage(3, 84);

    private static final InventorySlotLayout DISPENSER = new InventorySlotLayout(45)
            .grid(0, 3, 3, 62, 17)
            .playerStorage(9, 84);

    private final int[] x;
    private final int[] y;

    private InventorySlotLayout(int slotCount) {
        this.x = new int[slotCount];
        this.y = new int[slotCount];
    }

    private static InventorySlotLayout chest(int rows) {
        int containerSlots = rows * 9;
        return new InventorySlotLayout(containerSlots + 36)
                .grid(0, 9, rows, 8, 18)
                .playerStorage(containerSlots, 18 + rows * SLOT_PITCH + 13);
    }

    static InventorySlotLayout player(ClientVersion version) {
        return version.isOlderThan(ClientVersion.V_1_9) ? PLAYER_LEGACY : PLAYER_MODERN;
    }

    static InventorySlotLayout fromOpenWindow(WrapperPlayServerOpenWindow open) {
        if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_14)) {
            MenuType menuType = MenuType.getMenuType(open.getType());
            return switch (menuType) {
                case GENERIC_9x1 -> CHEST_BY_ROWS[1];
                case GENERIC_9x2 -> CHEST_BY_ROWS[2];
                case GENERIC_9x3 -> CHEST_BY_ROWS[3];
                case GENERIC_9x4 -> CHEST_BY_ROWS[4];
                case GENERIC_9x5 -> CHEST_BY_ROWS[5];
                case GENERIC_9x6 -> CHEST_BY_ROWS[6];
                case SHULKER_BOX -> SHULKER_BOX;
                case CRAFTING -> CRAFTING;
                case HOPPER -> HOPPER;
                case FURNACE, BLAST_FURNACE, SMOKER -> FURNACE;
                case GENERIC_3x3 -> DISPENSER;
                default -> GRID_FALLBACK;
            };
        }

        String legacyType = open.getLegacyType();
        if (legacyType == null) {
            return GRID_FALLBACK;
        }
        return switch (legacyType.toLowerCase(Locale.ROOT)) {
            case "minecraft:chest", "minecraft:container" -> {
                int slots = open.getLegacySlots();
                int rows = slots / 9;
                yield (slots % 9 == 0 && rows >= 1 && rows <= 6) ? CHEST_BY_ROWS[rows] : GRID_FALLBACK;
            }
            case "minecraft:shulker_box" -> SHULKER_BOX;
            case "minecraft:crafting_table", "minecraft:crafting" -> CRAFTING;
            case "minecraft:hopper" -> HOPPER;
            case "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker" -> FURNACE;
            case "minecraft:dispenser", "minecraft:dropper" -> DISPENSER;
            default -> GRID_FALLBACK;
        };
    }

    private InventorySlotLayout slot(int index, int left, int top) {
        x[index] = left;
        y[index] = top;
        return this;
    }

    private InventorySlotLayout grid(int firstSlot, int columns, int rows, int left, int top) {
        for (int i = 0; i < columns * rows; i++) {
            slot(firstSlot + i, left + (i % columns) * SLOT_PITCH, top + (i / columns) * SLOT_PITCH);
        }
        return this;
    }

    private InventorySlotLayout playerStorage(int firstSlot, int top) {
        return grid(firstSlot, 9, 3, 8, top).grid(firstSlot + 27, 9, 1, 8, top + 58);
    }

    double distance(int from, int to) {
        if (from < 0 || from >= x.length || to < 0 || to >= x.length) {
            return Math.hypot((from % 9) - (to % 9), (from / 9) - (to / 9));
        }
        return Math.hypot((x[from] - x[to]) / (double) SLOT_PITCH, (y[from] - y[to]) / (double) SLOT_PITCH);
    }
}
