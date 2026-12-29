package cc.watchneko.utils.inventory;

import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemEquippable;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemType;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;

import java.util.Optional;

public enum EquipmentType {
    MAINHAND,
    OFFHAND,
    FEET,
    LEGS,
    CHEST,
    HEAD;

    public static EquipmentType byArmorID(int id) {
        return switch (id) {
            case 0 -> HEAD;
            case 1 -> CHEST;
            case 2 -> LEGS;
            case 3 -> FEET;
            default -> MAINHAND;
        };
    }

    public static EquipmentType getEquipmentSlotForItem(ItemStack itemStack) {
        Optional<ItemEquippable> equippable = itemStack.getComponent(ComponentTypes.EQUIPPABLE);
        if (equippable.isPresent()) {
            return switch (equippable.get().getSlot()) {
                case HELMET -> HEAD;
                case CHEST_PLATE -> CHEST;
                case LEGGINGS -> LEGS;
                case BOOTS -> FEET;
                case OFF_HAND -> OFFHAND;
                default -> MAINHAND;
            };
        }

        ItemType item = itemStack.getType();
        String key = item.getName().getKey();
        if (item == ItemTypes.CARVED_PUMPKIN || (key.contains("skull") ||
                (key.contains("head") && !key.contains("piston")))) {
            return HEAD;
        }
        if (item == ItemTypes.ELYTRA) {
            return CHEST;
        }
        if (item == ItemTypes.LEATHER_BOOTS || item == ItemTypes.CHAINMAIL_BOOTS
                || item == ItemTypes.IRON_BOOTS || item == ItemTypes.DIAMOND_BOOTS
                || item == ItemTypes.GOLDEN_BOOTS || item == ItemTypes.NETHERITE_BOOTS
                || item == ItemTypes.COPPER_BOOTS) {
            return FEET;
        }
        if (item == ItemTypes.LEATHER_LEGGINGS || item == ItemTypes.CHAINMAIL_LEGGINGS
                || item == ItemTypes.IRON_LEGGINGS || item == ItemTypes.DIAMOND_LEGGINGS
                || item == ItemTypes.GOLDEN_LEGGINGS || item == ItemTypes.NETHERITE_LEGGINGS
                || item == ItemTypes.COPPER_LEGGINGS) {
            return LEGS;
        }
        if (item == ItemTypes.LEATHER_CHESTPLATE || item == ItemTypes.CHAINMAIL_CHESTPLATE
                || item == ItemTypes.IRON_CHESTPLATE || item == ItemTypes.DIAMOND_CHESTPLATE
                || item == ItemTypes.GOLDEN_CHESTPLATE || item == ItemTypes.NETHERITE_CHESTPLATE
                || item == ItemTypes.COPPER_CHESTPLATE) {
            return CHEST;
        }
        if (item == ItemTypes.LEATHER_HELMET || item == ItemTypes.CHAINMAIL_HELMET
                || item == ItemTypes.IRON_HELMET || item == ItemTypes.DIAMOND_HELMET
                || item == ItemTypes.GOLDEN_HELMET || item == ItemTypes.NETHERITE_HELMET
                || item == ItemTypes.TURTLE_HELMET || item == ItemTypes.COPPER_HELMET) {
            return HEAD;
        }
        return ItemTypes.SHIELD == item ? OFFHAND : MAINHAND;
    }

    public static boolean canRightClickEquip(ItemStack itemStack, ClientVersion version) {
        if (itemStack.isEmpty()) return false;
        Optional<ItemEquippable> equippable = itemStack.getComponent(ComponentTypes.EQUIPPABLE);
        if (equippable.isPresent()) {
            return equippable.get().isSwappable();
        }
        ItemType item = itemStack.getType();
        if (item == ItemTypes.CARVED_PUMPKIN) return false;
        String key = item.getName().getKey();
        if (key.contains("skull") || (key.contains("head") && !key.contains("piston"))) {
            return false;
        }
        EquipmentType slot = getEquipmentSlotForItem(itemStack);
        return slot == FEET || slot == LEGS || slot == CHEST || slot == HEAD;
    }

    public boolean isArmor() {
        return this == FEET || this == LEGS || this == CHEST || this == HEAD;
    }

    public int getIndex() {
        return switch (this) {
            case MAINHAND, FEET -> 0;
            case OFFHAND, LEGS -> 1;
            case CHEST -> 2;
            case HEAD -> 3;
        };
    }
}
