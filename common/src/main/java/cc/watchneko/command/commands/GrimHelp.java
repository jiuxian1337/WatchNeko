package cc.watchneko.command.commands;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.command.BuildableCommand;
import cc.watchneko.platform.api.sender.Sender;
import cc.watchneko.utils.anticheat.MessageUtil;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.incendo.cloud.CommandManager;
import org.incendo.cloud.context.CommandContext;
import org.incendo.cloud.description.Description;

public class GrimHelp implements BuildableCommand {
    @Override
    public void register(CommandManager<Sender> commandManager) {
        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .literal("help", Description.of("Display help information"))
                        .permission("watchneko.help")
                        .handler(this::handleHelp)
        );
        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .permission("watchneko.help")
                        .handler(this::handleHelp)
        );
    }

    private void handleHelp(@NonNull CommandContext<Sender> context) {
        sendHelp(context.sender());
    }

    public static void sendHelp(@NonNull Sender sender) {
        for (String string : WatchNekoAPI.INSTANCE.getConfigManager().getConfig().getStringList("help")) {
            if (string == null) continue;
            string = MessageUtil.replacePlaceholders(sender, string);
            sender.sendMessage(MessageUtil.miniMessage(string));
        }
    }
}
