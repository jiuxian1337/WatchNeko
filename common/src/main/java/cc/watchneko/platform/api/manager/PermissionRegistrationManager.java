package cc.watchneko.platform.api.manager;

import cc.watchneko.platform.api.permissions.PermissionDefaultValue;

/**
 * Registers permissions with the platform.
 */
public interface PermissionRegistrationManager {

    /**
     * Registers a permission, or updates its default if it already exists.
     *
     * <p>Used for permissions generated at runtime (e.g. {@code watchneko.exempt.checkname}), so they
     * exist for permission checks and autocomplete as soon as the plugin starts.
     *
     * @param name         the permission node to register (e.g. {@code watchneko.exempt})
     * @param defaultValue the default value for the permission
     */
    void registerPermission(String name, PermissionDefaultValue defaultValue);
}
