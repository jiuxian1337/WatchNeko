package cc.watchneko.manager.init.start;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.command.SenderRequirement;
import cc.watchneko.command.commands.*;
import cc.watchneko.command.handler.GrimCommandFailureHandler;
import cc.watchneko.platform.api.sender.Sender;
import io.leangen.geantyref.TypeToken;
import org.incendo.cloud.CommandManager;
import org.incendo.cloud.exception.ArgumentParseException;
import org.incendo.cloud.exception.InvalidSyntaxException;
import org.incendo.cloud.exception.NoSuchCommandException;
import org.incendo.cloud.key.CloudKey;
import org.incendo.cloud.processors.requirements.RequirementApplicable;
import org.incendo.cloud.processors.requirements.RequirementPostprocessor;
import org.incendo.cloud.processors.requirements.Requirements;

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
        commandManager.exceptionController().registerHandler(InvalidSyntaxException.class,
                c -> GrimHelp.sendHelp(c.context().sender()));
        commandManager.exceptionController().registerHandler(ArgumentParseException.class,
                c -> GrimHelp.sendHelp(c.context().sender()));
        commandManager.exceptionController().registerHandler(NoSuchCommandException.class,
                c -> GrimHelp.sendHelp(c.context().sender()));
        commandsRegistered = true;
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
