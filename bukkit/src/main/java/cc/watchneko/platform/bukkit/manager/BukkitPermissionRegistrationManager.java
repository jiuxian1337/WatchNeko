package cc.watchneko.platform.bukkit.manager;

import cc.watchneko.platform.api.manager.PermissionRegistrationManager;
import cc.watchneko.platform.api.permissions.PermissionDefaultValue;
import cc.watchneko.platform.bukkit.utils.convert.BukkitConversionUtils;
import org.bukkit.Bukkit;
import org.bukkit.permissions.Permission;

public class BukkitPermissionRegistrationManager implements PermissionRegistrationManager {
    /**
     * Registers a permission, or updates its default if it already exists.
     *
     * <p>Used for dynamic permissions such as {@code watchneko.exempt.checkname}, which are generated at
     * runtime. Static permissions (e.g. {@code watchneko.exempt}) are registered in {@code plugin.yml}.
     *
     * @param name         the permission node to register (e.g. {@code watchneko.exempt.checkname})
     * @param defaultValue the default value for the permission
     */
    @Override
    public void registerPermission(String name, PermissionDefaultValue defaultValue) {
        final Permission bukkitPermission = Bukkit.getPluginManager().getPermission(name);
        if (bukkitPermission == null) {
            Bukkit.getPluginManager().addPermission(new Permission(name, BukkitConversionUtils.toBukkitPermissionDefault(defaultValue)));
        } else {
            bukkitPermission.setDefault(BukkitConversionUtils.toBukkitPermissionDefault(defaultValue));
        }
    }
}
