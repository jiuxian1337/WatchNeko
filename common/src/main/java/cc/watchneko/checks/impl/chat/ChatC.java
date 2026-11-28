package cc.watchneko.checks.impl.chat;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.GuiMovementCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientChatMessage;
import org.jetbrains.annotations.Nullable;

import java.util.function.Predicate;
import java.util.regex.Pattern;

@CheckData(name = "ChatC", description = "Moving while chatting", experimental = true)
public class ChatC extends GuiMovementCheck {
    // optionally allow cheats like autogg
    private @Nullable Predicate<String> exemptRegex;

    public ChatC(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        super.onPacketReceive(event);
        if (event.isCancelled() || event.getPacketType() != PacketType.Play.Client.CHAT_MESSAGE) return;
        String message = new WrapperPlayClientChatMessage(event).getMessage();
        // Book and command-key actions do not require a focused chat screen.
        if (!message.startsWith("/") && (exemptRegex == null || !exemptRegex.test(message))) {
            observeGuiAction(event);
        }
    }

    @Override
    public void onReload(ConfigManager config) {
        String regexString = config.getStringElse(getConfigName() + ".exempt-regex", null);
        exemptRegex = regexString == null ? null : Pattern.compile(regexString).asMatchPredicate();
    }
}
