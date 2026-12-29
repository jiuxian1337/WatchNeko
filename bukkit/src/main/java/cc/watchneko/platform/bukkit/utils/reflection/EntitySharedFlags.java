package cc.watchneko.platform.bukkit.utils.reflection;

import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.reflection.ReflectionUtils;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.Consumer;

/**
 * Forces the server to resend an entity's shared entity flags.
 *
 * <p>The shared flags metadata field carries the gliding bit. When a check cancels a glide start,
 * the client keeps showing the gliding pose until the server rewrites that field, so the next
 * movement packet disagrees with the server. Marking the field dirty makes the server resend it and
 * realigns both sides.
 *
 * <p>Both the field and its accessor are obfuscated per server version, so every mapping is resolved
 * once at class initialisation. Servers outside the mapping log a warning once and keep working
 * without resync.
 */
public final class EntitySharedFlags {
    private static final Consumer<Player> RESYNC;

    static {
        Consumer<Player> resync = null;

        try {
            final String nmsPackage;

            Class<?> craftEntity = ReflectionUtils.getClass("org.bukkit.craftbukkit.entity.CraftEntity");
            if (craftEntity != null) {
                nmsPackage = null;
            } else {
                String[] parts = Bukkit.getServer().getClass().getPackageName().split("\\.");
                if (parts.length <= 3) {
                    throw new IllegalStateException("unsupported CraftBukkit package: " + Bukkit.getServer().getClass().getPackageName());
                }
                nmsPackage = parts[3];
                craftEntity = Class.forName("org.bukkit.craftbukkit." + nmsPackage + ".entity.CraftEntity");
            }

            final Method getHandle = craftEntity.getMethod("getHandle");
            final Class<?> entity = getHandle.getReturnType();

            final Method getDataWatcher = nmsPackage != null ? resolveGetDataWatcher(entity, nmsPackage) : entity.getMethod("getEntityData");

            final Class<?> dataWatcher = getDataWatcher.getReturnType();

            final Method markDirty;
            final Object sharedFlagsId;

            if (PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_9)) {
                markDirty = dataWatcher.getMethod("update", int.class);
                sharedFlagsId = 0;
            } else {
                final Field field = nmsPackage != null ? resolveSharedFlagsField(entity, nmsPackage) : entity.getDeclaredField("DATA_SHARED_FLAGS_ID");
                field.setAccessible(true);

                markDirty = dataWatcher.getMethod("markDirty", field.getType());
                sharedFlagsId = field.get(null);
            }

            resync = player -> {
                try {
                    final Object handle = getHandle.invoke(player);
                    final Object watcher = getDataWatcher.invoke(handle);
                    markDirty.invoke(watcher, sharedFlagsId);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            };
        } catch (Throwable t) {
            LogUtil.error("Failed to resolve shared entity flags, gliding state will not be resynced", t);
        }

        RESYNC = resync;
    }

    private static Method resolveGetDataWatcher(Class<?> entity, String nmsPackage) throws NoSuchMethodException {
        Method unobfuscated = ReflectionUtils.getMethod(entity, "getEntityData");
        if (unobfuscated != null) return unobfuscated;
        return entity.getMethod(switch (nmsPackage) {
            case "v1_8_R3", "v1_9_R1", "v1_9_R2", "v1_10_R1",
                 "v1_11_R1", "v1_12_R1", "v1_13_R1", "v1_13_R2",
                 "v1_14_R1", "v1_15_R1", "v1_16_R1", "v1_16_R2",
                 "v1_16_R3", "v1_17_R1" -> "getDataWatcher";
            case "v1_18_R1", "v1_18_R2", "v1_19_R1" -> "ai";
            case "v1_19_R2", "v1_20_R2" -> "al";
            case "v1_19_R3", "v1_20_R1" -> "aj";
            case "v1_20_R3" -> "an";
            case "v1_20_R4" -> "ap";
            case "v1_21_R1", "v1_21_R4" -> "ar";
            case "v1_21_R2", "v1_21_R3", "v1_21_R5" -> "au";
            case "v1_21_R6" -> "aC";
            case "v1_21_R7" -> "aD";
            default -> throw new IllegalStateException("unsupported server version: " + nmsPackage);
        });
    }

    private static Field resolveSharedFlagsField(Class<?> entity, String nmsPackage) throws NoSuchFieldException {
        try {
            return entity.getDeclaredField("DATA_SHARED_FLAGS_ID");
        } catch (NoSuchFieldException ignored) {
            return entity.getDeclaredField(switch (nmsPackage) {
                case "v1_9_R1" -> "ax";
                case "v1_9_R2" -> "ay";
                case "v1_10_R1", "v1_18_R1" -> "aa";
                case "v1_11_R1", "v1_12_R1", "v1_17_R1",
                     "v1_18_R2", "v1_19_R1", "v1_19_R2" -> "Z";
                case "v1_13_R1", "v1_13_R2" -> "ac";
                case "v1_14_R1" -> "W";
                case "v1_15_R1", "v1_16_R1" -> "T";
                case "v1_16_R2", "v1_16_R3" -> "S";
                case "v1_19_R3", "v1_20_R1" -> "an";
                case "v1_20_R2", "v1_20_R3" -> "ao";
                case "v1_20_R4", "v1_21_R1" -> "ap";
                case "v1_21_R2", "v1_21_R3", "v1_21_R4" -> "am";
                case "v1_21_R5" -> "az";
                case "v1_21_R6", "v1_21_R7" -> "aA";
                default -> throw new IllegalStateException("unsupported server version: " + nmsPackage);
            });
        }
    }

    private EntitySharedFlags() {
    }

    public static void resync(Player player) {
        if (RESYNC == null) return;
        RESYNC.accept(player);
    }
}
