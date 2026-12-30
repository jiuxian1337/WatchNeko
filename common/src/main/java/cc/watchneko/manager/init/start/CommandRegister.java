package cc.watchneko.manager.init.start;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.command.SenderRequirement;
import cc.watchneko.command.commands.*;
import cc.watchneko.command.handler.GrimCommandFailureHandler;
import cc.watchneko.platform.api.sender.Sender;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.MessageUtil;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import io.leangen.geantyref.TypeToken;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.incendo.cloud.Command;
import org.incendo.cloud.CommandManager;
import org.incendo.cloud.exception.InvalidSyntaxException;
import org.incendo.cloud.exception.NoSuchCommandException;
import org.incendo.cloud.key.CloudKey;
import org.incendo.cloud.processors.requirements.RequirementApplicable;
import org.incendo.cloud.processors.requirements.RequirementPostprocessor;
import org.incendo.cloud.processors.requirements.Requirements;
import org.incendo.cloud.services.type.ConsumerService;

import java.util.function.Supplier;

public class CommandRegister implements StartableInitable {

    public static final CloudKey<Requirements<Sender, SenderRequirement>>
            REQUIREMENT_KEY = CloudKey.of(
            "requirements",
            new TypeToken<>() {
            }
    );

    public static final RequirementApplicable.RequirementApplicableFactory<Sender,
            SenderRequirement> REQUIREMENT_FACTORY = RequirementApplicable.factory(REQUIREMENT_KEY);


    private static boolean commandsRegistered = false;
    private final Supplier<CommandManager<Sender>> commandManagerSupplier;

    public CommandRegister(Supplier<CommandManager<Sender>> commandManagerSupplier) {
        this.commandManagerSupplier = commandManagerSupplier;
    }

    // Public static method that can be called on platforms where command must be registered earlier than InitManager.load()
    public static void registerCommands(CommandManager<Sender> commandManager) {
        if (commandsRegistered) return;
        new GrimPerf().register(commandManager);
        new GrimDebug().register(commandManager);
        new GrimAlerts().register(commandManager);
        new GrimProfile().register(commandManager);
        new GrimSendAlert().register(commandManager);
        new GrimHelp().register(commandManager);
        new GrimHistory().register(commandManager);
        new GrimReload().register(commandManager);
        new GrimSpectate().register(commandManager);
        new GrimStopSpectating().register(commandManager);
        new GrimLog().register(commandManager);
        new GrimVerbose().register(commandManager);
        new GrimVersion().register(commandManager);
        new GrimDump().register(commandManager);
        new GrimBrands().register(commandManager);
        new GrimList().register(commandManager);
        new GrimRecord().register(commandManager);

        final RequirementPostprocessor<Sender, SenderRequirement>
                senderRequirementPostprocessor = RequirementPostprocessor.of(
                REQUIREMENT_KEY,
                new GrimCommandFailureHandler()
        );
        commandManager.registerCommandPostProcessor(senderRequirementPostprocessor);
        commandManager.registerCommandPreProcessor(context -> {
            if (context.commandContext().isSuggestions()) return;
            Sender sender = context.commandContext().sender();
            if (!hasAnyCommandPermission(commandManager, sender)) {
                sendUnknownCommand(sender, context.commandContext().rawInput().input());
                ConsumerService.interrupt();
            }
        });
        commandManager.exceptionController().registerHandler(InvalidSyntaxException.class, c -> {
            Sender sender = c.context().sender();
            if (sender.hasPermission("watchneko.help")) {
                GrimHelp.sendHelp(sender);
            } else {
                sender.sendMessage(MessageUtil.miniMessage(c.exception().correctSyntax()).colorIfAbsent(NamedTextColor.RED));
            }
        });
        commandManager.exceptionController().registerHandler(NoSuchCommandException.class, c -> {
            Sender sender = c.context().sender();
            if (sender.hasPermission("watchneko.help")) {
                GrimHelp.sendHelp(sender);
            } else {
                sendUnknownCommand(sender, c.context().rawInput().input());
            }
        });
        commandsRegistered = true;
    }

    private static boolean hasAnyCommandPermission(CommandManager<Sender> commandManager, Sender sender) {
        for (Command<Sender> command : commandManager.commands()) {
            if (commandManager.testPermission(sender, command.commandPermission()).allowed()) {
                return true;
            }
        }
        return false;
    }

    private static void sendUnknownCommand(Sender sender, String rawInput) {
        PlayerData playerData = sender.isPlayer()
                ? WatchNekoAPI.INSTANCE.getPlayerDataManager().getPlayer(sender.getUniqueId())
                : null;
        boolean legacy = playerData != null
                ? playerData.getClientVersion().isOlderThan(ClientVersion.V_1_13)
                : PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_1_13);
        if (legacy) {
            sender.sendMessage(Component.translatable("commands.generic.notFound", NamedTextColor.RED));
            return;
        }
        sender.sendMessage(Component.translatable("command.unknown.command", NamedTextColor.RED));
        if (rawInput != null && !rawInput.isEmpty()) {
            sender.sendMessage(Component.text(rawInput, NamedTextColor.RED, TextDecoration.UNDERLINED)
                    .append(Component.translatable("command.context.here", NamedTextColor.RED, TextDecoration.ITALIC)));
        }
    }


    @Override
    public void start() {
        CommandManager<Sender> commandManager = commandManagerSupplier.get();
        registerCommands(commandManager);

        if (WatchNekoAPI.INSTANCE.getConfigManager().getConfig().getBooleanElse("check-for-updates", true)) {
            GrimVersion.checkForUpdatesAsync(WatchNekoAPI.INSTANCE.getPlatformServer().getConsoleSender());
        }
    }
}
