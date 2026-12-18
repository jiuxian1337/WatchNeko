package cc.watchneko.checks.impl.crash;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

@CheckData(name = "CrashO", description = "Plugin message channel and registration limits", experimental = true, setback = -1)
public final class CrashO extends ExperimentalCrashCheck {
    private static final Pattern CHANNEL_KEY = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final String BUNGEE_ALIAS = "BungeeCord";
    private static final String BUNGEE_CHANNEL = "bungeecord:main";
    private int maxPayloadBytes;
    private int maxChannels;
    private Set<String> blockedChannels;

    public CrashO(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        maxPayloadBytes = setting(config, "max-payload-bytes", InboundPluginMessage.MAX_PAYLOAD_BYTES,
                InboundPluginMessage.MAX_PAYLOAD_BYTES);
        maxChannels = setting(config, "max-registered-channels-per-packet", 128, 4096);
        blockedChannels = config.getStringListElse("CrashO.blocked-channels", List.of()).stream()
                .map(CrashO::canonicalChannel).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    void checkPacket(PacketReceiveEvent event) {
        if (event.getPacketType() != PacketType.Play.Client.PLUGIN_MESSAGE
                && event.getPacketType() != PacketType.Configuration.Client.PLUGIN_MESSAGE) return;
        var message = InboundPluginMessage.read(event);
        if (message == null) {
            reject(event, "plugin-channel-format");
            return;
        }
        String channel = message.channel();
        boolean legacy = event.getServerVersion().isOlderThan(ServerVersion.V_1_13);
        int maximum = legacy && CrashJ.isLegacyBookChannel(channel)
                ? InboundPluginMessage.MAX_PAYLOAD_BYTES : maxPayloadBytes;
        if (!validChannel(channel, legacy)) {
            reject(event, "plugin-channel-format");
            return;
        }
        int size = message.size();
        if (size > InboundPluginMessage.MAX_PAYLOAD_BYTES) {
            reject(event, "plugin-payload-size bytes=" + size);
            return;
        }
        if (size > maximum) {
            restrict(event, "plugin-payload-budget bytes=" + size);
            return;
        }
        if (isRegistration(channel)) {
            switch (registration(message.data(), legacy, maxChannels)) {
                case MALFORMED -> {
                    reject(event, "plugin-channel-registration");
                    return;
                }
                case OVER_BUDGET -> {
                    restrict(event, "plugin-channel-registration-budget");
                    return;
                }
            }
        }
        if (blockedChannels.contains(canonicalChannel(channel))) {
            restrict(event, "plugin-channel-restricted");
        }
    }

    private static boolean isRegistration(String channel) {
        return "REGISTER".equals(channel) || "UNREGISTER".equals(channel)
                || "minecraft:register".equals(channel) || "minecraft:unregister".equals(channel);
    }

    enum Registration { VALID, OVER_BUDGET, MALFORMED }

    static Registration registration(byte[] payload, boolean legacy, int maximum) {
        final String names;
        try {
            names = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
        } catch (CharacterCodingException ex) {
            return Registration.MALFORMED;
        }
        int start = 0;
        int count = 0;
        while (start < names.length()) {
            int separator = names.indexOf(0, start);
            int end = separator < 0 ? names.length() : separator;
            if (!validChannel(names.substring(start, end), legacy)) return Registration.MALFORMED;
            count++;
            if (separator < 0) break;
            start = separator + 1;
        }
        return count > maximum ? Registration.OVER_BUDGET : Registration.VALID;
    }

    private static boolean validChannel(String channel, boolean legacy) {
        if (channel == null || channel.isEmpty()) return false;
        if (!legacy) return CHANNEL_KEY.matcher(canonicalChannel(channel)).matches();
        return channel.length() <= 20 && channel.chars().noneMatch(Character::isISOControl);
    }

    private static String canonicalChannel(String channel) {
        return BUNGEE_ALIAS.equals(channel) ? BUNGEE_CHANNEL : channel;
    }
}
