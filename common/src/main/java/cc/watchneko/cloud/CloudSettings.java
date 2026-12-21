package cc.watchneko.cloud;

import java.util.Objects;

/**
 * What the plugin knows about its own identity towards the cloud: the tenant's API key and this
 * server's id. Both become request headers.
 *
 * <p>The endpoint belongs to the transport that owns the base URL.
 */
public record CloudSettings(String apiKey, String serverId, int version, boolean shadow) {

    public CloudSettings(String apiKey, String serverId) {
        this(apiKey, serverId, CloudContract.CONTRACT_VERSION, false);
    }

    public CloudSettings {
        Objects.requireNonNull(apiKey, "apiKey");
        Objects.requireNonNull(serverId, "serverId");
        CloudContract.featureDimensions(version);
    }
}
