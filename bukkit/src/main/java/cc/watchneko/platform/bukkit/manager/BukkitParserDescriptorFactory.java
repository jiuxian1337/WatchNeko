package cc.watchneko.platform.bukkit.manager;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.platform.api.Platform;
import cc.watchneko.platform.api.command.PlayerSelector;
import cc.watchneko.platform.api.manager.CommandAdapter;
import cc.watchneko.platform.api.sender.Sender;
import cc.watchneko.platform.bukkit.command.BukkitPlayerSelectorParser;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.incendo.cloud.bukkit.BukkitCommandContextKeys;
import org.incendo.cloud.parser.ParserDescriptor;
import org.incendo.cloud.suggestion.Suggestion;
import org.incendo.cloud.suggestion.SuggestionProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class BukkitParserDescriptorFactory implements CommandAdapter {

    // Parser is kept as a field because its stateless
    private final BukkitPlayerSelectorParser<Sender> bukkitPlayerSelectorParser = new BukkitPlayerSelectorParser<>();

    @Override
    public ParserDescriptor<Sender, PlayerSelector> singlePlayerSelectorParser() {
        return bukkitPlayerSelectorParser.descriptor();
    }

    // TODO (Cross-platform) better + brigadier suggestions
    @Override
    public SuggestionProvider<Sender> onlinePlayerSuggestions() {
        return (context, input) -> {
            CommandSender bukkit = context.get(BukkitCommandContextKeys.BUKKIT_COMMAND_SENDER);
            if (!(bukkit instanceof Player viewer) || WatchNekoAPI.INSTANCE.getPlatform() == Platform.FOLIA) {
                return CompletableFuture.completedFuture(collectPlayerSuggestions(bukkit, false));
            }
            if (Bukkit.isPrimaryThread()) {
                return CompletableFuture.completedFuture(collectPlayerSuggestions(viewer, true));
            }
            CompletableFuture<Iterable<Suggestion>> future = new CompletableFuture<>();
            WatchNekoAPI.INSTANCE.getScheduler().getGlobalRegionScheduler().run(
                    WatchNekoAPI.INSTANCE.getGrimPlugin(),
                    () -> {
                        try {
                            future.complete(collectPlayerSuggestions(viewer, true));
                        } catch (Throwable ignored) {
                            future.complete(List.of());
                        }
                    }
            );
            return future;
        };
    }

    private static List<Suggestion> collectPlayerSuggestions(CommandSender bukkit, boolean checkCanSee) {
        List<Suggestion> suggestions = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!checkCanSee || !(bukkit instanceof Player viewer) || viewer.canSee(player)) {
                suggestions.add(Suggestion.suggestion(player.getName()));
            }
        }
        return suggestions;
    }
}
