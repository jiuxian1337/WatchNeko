package cc.watchneko.platform.bukkit.manager;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.platform.api.Platform;
import cc.watchneko.platform.api.manager.ItemResetHandler;
import cc.watchneko.platform.api.player.PlatformPlayer;
import cc.watchneko.platform.bukkit.player.BukkitPlatformPlayer;
import cc.watchneko.platform.bukkit.utils.reflection.PaperUtils;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.reflection.ReflectionUtils;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import lombok.SneakyThrows;
import org.bukkit.Bukkit;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;

public class BukkitItemResetHandler implements ItemResetHandler {
    private final @NotNull ItemUsageReset resetItemUsage = createItemUsageResetFunction();
    private final @NotNull ItemUsageHandGetter itemUsageHandGetter = createItemUsageHandGetterFunction();

    @Override
    public void resetItemUsage(@Nullable PlatformPlayer player) {
        if (player == null) return;
        if (WatchNekoAPI.INSTANCE.getPlatform() == Platform.FOLIA) {
            WatchNekoAPI.INSTANCE.getScheduler().getEntityScheduler().execute(
                    player, WatchNekoAPI.INSTANCE.getGrimPlugin(),
                    () -> invokeReset(((BukkitPlatformPlayer) player).getNative()), null, 0);
            return;
        }
        invokeReset(((BukkitPlatformPlayer) player).getNative());
    }

    @SneakyThrows
    private void invokeReset(@NotNull Player player) {
        resetItemUsage.accept(player);
    }

    @Override
    @SneakyThrows
    public @Nullable InteractionHand getItemUsageHand(@Nullable PlatformPlayer platformPlayer) {
        return platformPlayer == null ? null
                : itemUsageHandGetter.apply(((BukkitPlatformPlayer) platformPlayer).getNative());
    }

    private @Nullable String extractNmsPackage() {
        String[] parts = Bukkit.getServer().getClass().getPackageName().split("\\.");
        return parts.length > 3 ? parts[3] : null;
    }

    private @NotNull ItemUsageReset createItemUsageResetFunction() {
        ServerVersion version = PacketEvents.getAPI().getServerManager().getVersion();
        try {
            if (version.isNewerThan(ServerVersion.V_1_17) && PaperUtils.PAPER) {
                if (version.isOlderThan(ServerVersion.V_1_19)) {
                    return LivingEntity::clearActiveItem;
                }

                Class<?> craftLivingEntity = ReflectionUtils.getClass("org.bukkit.craftbukkit.entity.CraftLivingEntity");
                boolean obfuscated = false;
                if (craftLivingEntity == null) {
                    String nmsPackage = extractNmsPackage();
                    if (nmsPackage == null) throw new IllegalStateException("CraftLivingEntity not found");
                    craftLivingEntity = Class.forName("org.bukkit.craftbukkit." + nmsPackage + ".entity.CraftLivingEntity");
                    obfuscated = true;
                }

                Method getHandle = craftLivingEntity.getMethod("getHandle");
                Method setLivingEntityFlag = ReflectionUtils.getMethod(
                        getHandle.getReturnType(), obfuscated ? "c" : "setLivingEntityFlag", int.class, boolean.class);
                if (setLivingEntityFlag == null && obfuscated) {
                    setLivingEntityFlag = ReflectionUtils.getMethod(getHandle.getReturnType(), "setLivingEntityFlag", int.class, boolean.class);
                }
                if (setLivingEntityFlag == null) {
                    return LivingEntity::clearActiveItem;
                }
                setLivingEntityFlag.setAccessible(true);
                Method flagMethod = setLivingEntityFlag;

                return player -> {
                    // no gameevent, no exception
                    flagMethod.invoke(getHandle.invoke(player), 1, false);
                    player.clearActiveItem();
                };
            }

            if (version == ServerVersion.V_1_8_8) {
                Method getHandle = Class.forName("org.bukkit.craftbukkit.v1_8_R3.entity.CraftHumanEntity").getMethod("getHandle");
                Method clearActiveItem = getHandle.getReturnType().getMethod("bV");
                Method isUsingItem = getHandle.getReturnType().getMethod("bS");

                return player -> {
                    Object handle = getHandle.invoke(player);
                    clearActiveItem.invoke(handle);

                    // in 1.8 we need to resync item usage manually,
                    // only do so if the player was using an item
                    if ((boolean) isUsingItem.invoke(handle)) {
                        player.updateInventory();
                    }
                };
            }

            Class<?> craftLivingEntity = ReflectionUtils.getClass("org.bukkit.craftbukkit.entity.CraftLivingEntity");
            String nmsPackage = null;
            if (craftLivingEntity == null) {
                nmsPackage = extractNmsPackage();
                if (nmsPackage == null) {
                    throw new IllegalStateException("Unsupported CraftBukkit package: " + Bukkit.getServer().getClass().getPackageName());
                }
                craftLivingEntity = Class.forName("org.bukkit.craftbukkit." + nmsPackage + ".entity.CraftLivingEntity");
            }

            Method getHandle = craftLivingEntity.getMethod("getHandle");
            Class<?> nmsLiving = getHandle.getReturnType();
            Method clearActiveItem = ReflectionUtils.getMethod(nmsLiving, "stopUsingItem");
            if (clearActiveItem == null) {
                clearActiveItem = ReflectionUtils.getMethod(nmsLiving, "clearActiveItem");
            }
            if (clearActiveItem == null && nmsPackage != null) {
                clearActiveItem = nmsLiving.getMethod(switch (nmsPackage) {
                    case "v1_9_R1" -> "cz";
                    case "v1_9_R2" -> "cA";
                    case "v1_10_R1" -> "cE";
                    case "v1_11_R1" -> "cF";
                    case "v1_12_R1" -> "cN";
                    case "v1_13_R1", "v1_13_R2" -> "da";
                    case "v1_14_R1" -> "dp";
                    case "v1_15_R1" -> "dH";
                    case "v1_16_R1", "v1_16_R2", "v1_16_R3", "v1_17_R1" -> "clearActiveItem";
                    case "v1_18_R1" -> "eR";
                    case "v1_18_R2" -> "eS";
                    case "v1_19_R1" -> "eZ";
                    case "v1_19_R2" -> "ff";
                    case "v1_19_R3" -> "fk";
                    case "v1_20_R1" -> "fo";
                    case "v1_20_R2" -> "fs";
                    case "v1_20_R3" -> "ft";
                    case "v1_20_R4" -> "fB";
                    case "v1_21_R1" -> "fx";
                    case "v1_21_R2", "v1_21_R3", "v1_21_R4" -> "fF";
                    default -> throw new IllegalStateException("Unsupported server version: " + version.getReleaseName() + " (" + nmsPackage + ")");
                });
            }
            if (clearActiveItem == null) {
                throw new NoSuchMethodException("clearActiveItem/stopUsingItem not found on " + nmsLiving.getName());
            }

            Method finalClearActiveItem = clearActiveItem;
            if (version.isOlderThan(ServerVersion.V_1_19)) {
                return player -> finalClearActiveItem.invoke(getHandle.invoke(player));
            } else {
                Method setLivingEntityFlag = ReflectionUtils.getMethod(nmsLiving, "setLivingEntityFlag", int.class, boolean.class);
                if (setLivingEntityFlag == null) {
                    setLivingEntityFlag = nmsLiving.getDeclaredMethod("c", int.class, boolean.class);
                }
                setLivingEntityFlag.setAccessible(true);
                Method finalSetFlag = setLivingEntityFlag;

                return player -> {
                    final Object handle = getHandle.invoke(player);
                    // no gameevent, no exception
                    finalSetFlag.invoke(handle, 1, false);
                    finalClearActiveItem.invoke(handle);
                };
            }
        } catch (Throwable t) {
            LogUtil.warn("Failed to initialize NMS item usage reset handler (" + version.getReleaseName() + "); falling back to safe reset: " + t.getMessage());
            if (ReflectionUtils.hasMethod(LivingEntity.class, "clearActiveItem")) {
                return LivingEntity::clearActiveItem;
            }
            return player -> {};
        }
    }

    private @NotNull ItemUsageHandGetter createItemUsageHandGetterFunction() {
        ServerVersion version = PacketEvents.getAPI().getServerManager().getVersion();
        try {
            if (version.isNewerThanOrEquals(ServerVersion.V_1_16_5) && PaperUtils.PAPER) {
                return player -> player.isHandRaised()
                        ? player.getHandRaised() == EquipmentSlot.OFF_HAND
                        ? InteractionHand.OFF_HAND
                        : InteractionHand.MAIN_HAND
                        : null;
            }

            if (version == ServerVersion.V_1_8_8) {
                Method getHandle = Class.forName("org.bukkit.craftbukkit.v1_8_R3.entity.CraftHumanEntity").getMethod("getHandle");
                Method isUsingItem = getHandle.getReturnType().getMethod("bS");
                return player -> (boolean) isUsingItem.invoke(getHandle.invoke(player)) ? InteractionHand.MAIN_HAND : null;
            }

            Class<?> craftLivingEntity = ReflectionUtils.getClass("org.bukkit.craftbukkit.entity.CraftLivingEntity");
            String nmsPackage = null;
            if (craftLivingEntity == null) {
                nmsPackage = extractNmsPackage();
                if (nmsPackage == null) {
                    throw new IllegalStateException("Unsupported CraftBukkit package: " + Bukkit.getServer().getClass().getPackageName());
                }
                craftLivingEntity = Class.forName("org.bukkit.craftbukkit." + nmsPackage + ".entity.CraftLivingEntity");
            }

            Method getHandle = craftLivingEntity.getMethod("getHandle");
            Class<?> nmsLiving = getHandle.getReturnType();
            Method isUsingItem = ReflectionUtils.getMethod(nmsLiving, "isUsingItem");
            if (isUsingItem == null) {
                isUsingItem = ReflectionUtils.getMethod(nmsLiving, "isHandRaised");
            }
            if (isUsingItem == null && nmsPackage != null) {
                isUsingItem = nmsLiving.getMethod(switch (nmsPackage) {
                    case "v1_9_R1" -> "cs";
                    case "v1_9_R2" -> "ct";
                    case "v1_10_R1" -> "cx";
                    case "v1_11_R1", "v1_12_R1", "v1_13_R1", "v1_13_R2", "v1_14_R1",
                         "v1_15_R1", "v1_16_R1", "v1_16_R2", "v1_16_R3", "v1_17_R1" -> "isHandRaised";
                    case "v1_18_R1" -> "eL";
                    case "v1_18_R2" -> "eM";
                    case "v1_19_R1" -> "eT";
                    case "v1_19_R2" -> "eZ";
                    case "v1_19_R3" -> "fe";
                    case "v1_20_R1" -> "fi";
                    case "v1_20_R2" -> "fm";
                    case "v1_20_R3" -> "fn";
                    case "v1_20_R4" -> "fv";
                    case "v1_21_R1" -> "fr";
                    case "v1_21_R2", "v1_21_R3", "v1_21_R4" -> "fz";
                    default -> throw new IllegalStateException("Unsupported server version: " + version.getReleaseName() + " (" + nmsPackage + ")");
                });
            }

            Method getUsingItemHand = ReflectionUtils.getMethod(nmsLiving, "getUsedItemHand");
            if (getUsingItemHand == null) {
                getUsingItemHand = ReflectionUtils.getMethod(nmsLiving, "getRaisedHand");
            }
            if (getUsingItemHand == null && nmsPackage != null) {
                getUsingItemHand = nmsLiving.getMethod(switch (nmsPackage) {
                    case "v1_9_R1" -> "ct";
                    case "v1_9_R2" -> "cu";
                    case "v1_10_R1" -> "cy";
                    case "v1_11_R1" -> "cz";
                    case "v1_12_R1" -> "cH";
                    case "v1_13_R1", "v1_13_R2", "v1_14_R1" -> "cU";
                    case "v1_15_R1", "v1_16_R1", "v1_16_R2", "v1_16_R3", "v1_17_R1" -> "getRaisedHand";
                    case "v1_18_R1" -> "eM";
                    case "v1_18_R2" -> "eN";
                    case "v1_19_R1" -> "eU";
                    case "v1_19_R2" -> "fa";
                    case "v1_19_R3" -> "ff";
                    case "v1_20_R1" -> "fj";
                    case "v1_20_R2" -> "fn";
                    case "v1_20_R3" -> "fo";
                    case "v1_20_R4" -> "fw";
                    case "v1_21_R1" -> "fs";
                    case "v1_21_R2", "v1_21_R3", "v1_21_R4" -> "fA";
                    default -> throw new IllegalStateException("Unsupported server version: " + version.getReleaseName() + " (" + nmsPackage + ")");
                });
            }

            if (isUsingItem == null || getUsingItemHand == null) {
                throw new NoSuchMethodException("isUsingItem/getUsedItemHand not found on " + nmsLiving.getName());
            }

            Method finalIsUsingItem = isUsingItem;
            Method finalGetUsingItemHand = getUsingItemHand;
            return player -> {
                final Object handle = getHandle.invoke(player);
                return (boolean) finalIsUsingItem.invoke(handle)
                        ? ((Enum<?>) finalGetUsingItemHand.invoke(handle)).ordinal() == 0
                        ? InteractionHand.MAIN_HAND
                        : InteractionHand.OFF_HAND
                        : null;
            };
        } catch (Throwable t) {
            LogUtil.warn("Failed to initialize NMS item usage hand getter (" + version.getReleaseName() + "); falling back: " + t.getMessage());
            if (ReflectionUtils.hasMethod(LivingEntity.class, "isHandRaised") && ReflectionUtils.hasMethod(LivingEntity.class, "getHandRaised")) {
                return player -> player.isHandRaised()
                        ? player.getHandRaised() == EquipmentSlot.OFF_HAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND
                        : null;
            }
            return player -> null;
        }
    }

    private interface ItemUsageReset {
        void accept(@NotNull Player player) throws Throwable;
    }

    private interface ItemUsageHandGetter {
        InteractionHand apply(@NotNull Player player) throws Throwable;
    }
}
