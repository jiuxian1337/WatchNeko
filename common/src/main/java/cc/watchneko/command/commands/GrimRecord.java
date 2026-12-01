package cc.watchneko.command.commands;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.cloud.CloudGateway;
import cc.watchneko.cloud.Label;
import cc.watchneko.cloud.RecordingSession;
import cc.watchneko.cloud.RecordingSessions;
import cc.watchneko.cloud.ReplayRecording;
import cc.watchneko.cloud.SampleUploadResult;
import cc.watchneko.command.BuildableCommand;
import cc.watchneko.command.CommandUtils;
import cc.watchneko.platform.api.command.PlayerSelector;
import cc.watchneko.platform.api.player.PlatformPlayer;
import cc.watchneko.platform.api.scheduler.TaskHandle;
import cc.watchneko.platform.api.sender.Sender;
import com.github.retrooper.packetevents.PacketEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.incendo.cloud.CommandManager;
import org.incendo.cloud.context.CommandContext;
import org.incendo.cloud.parser.standard.StringParser;
import org.incendo.cloud.suggestion.Suggestion;
import org.incendo.cloud.suggestion.SuggestionProvider;

import java.util.Locale;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Records a player's samples as training data, labelled at the start and resolved at the end.
 *
 * <pre>
 *   /watchneko record start &lt;player&gt; &lt;cheat|legit&gt;
 *   /watchneko record stop  &lt;player&gt; &lt;upload|discard&gt;
 * </pre>
 *
 * <p>The label is chosen before recording rather than after, because the admin knows what they are about to
 * record. The session is then either uploaded as one labelled batch or thrown away, so a bad recording
 * costs nothing and never reaches the dataset.
 *
 * <p>Recording needs an authenticated, reachable cloud — somewhere to upload the samples to. It does
 * <em>not</em> need a published model: the first model is trained from
 * exactly the samples a model-less server records. Requiring one here would make the first model
 * impossible to produce.
 */
public class GrimRecord implements BuildableCommand {

    private static final String PERMISSION = "watchneko.record";

    /** The only two labels a session can carry. */
    private static final SuggestionProvider<Sender> LABEL_SUGGESTIONS =
            CommandUtils.fromStrings("cheat", "legit");

    /** The only two ways to resolve a stopped session. */
    private static final SuggestionProvider<Sender> ACTION_SUGGESTIONS =
            CommandUtils.fromStrings("upload", "save", "discard");

    /**
     * The names of players who are currently being recorded.
     *
     * <p>Read at completion time rather than captured once: sessions start and stop while the server runs,
     * and a fixed list would offer names that are no longer recorded.
     */
    private static final SuggestionProvider<Sender> RECORDED_PLAYER_SUGGESTIONS =
            SuggestionProvider.blocking((context, input) -> RecordingSessions.all().stream()
                    .map(RecordingSession::playerName)
                    .distinct()
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .map(Suggestion::suggestion)
                    .toList());

    @Override
    public void register(final CommandManager<Sender> commandManager) {
        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .literal("record")
                        .literal("start")
                        .permission(PERMISSION)
                        .required("target", WatchNekoAPI.INSTANCE.getCommandAdapter().singlePlayerSelectorParser(),
                                WatchNekoAPI.INSTANCE.getCommandAdapter().onlinePlayerSuggestions())
                        .required("label", StringParser.stringParser(), LABEL_SUGGESTIONS)
                        .handler(context -> handleStart(context, false)));

        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .literal("record")
                        .literal("start-replay")
                        .permission(PERMISSION)
                        .required("target", WatchNekoAPI.INSTANCE.getCommandAdapter().singlePlayerSelectorParser(),
                                WatchNekoAPI.INSTANCE.getCommandAdapter().onlinePlayerSuggestions())
                        .required("label", StringParser.stringParser(), LABEL_SUGGESTIONS)
                        .optional("match", StringParser.stringParser())
                        .optional("server", StringParser.stringParser())
                        .handler(context -> handleStart(context, true)));

        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .literal("record")
                        .literal("replay")
                        .permission(PERMISSION)
                        .required("target", WatchNekoAPI.INSTANCE.getCommandAdapter().singlePlayerSelectorParser(),
                                WatchNekoAPI.INSTANCE.getCommandAdapter().onlinePlayerSuggestions())
                        .required("minutes", StringParser.stringParser(), CommandUtils.fromStrings("5", "10", "15", "30"))
                        .optional("label", StringParser.stringParser(), LABEL_SUGGESTIONS)
                        .optional("match", StringParser.stringParser())
                        .optional("server", StringParser.stringParser())
                        .handler(context -> handleStart(context, true)));

        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .literal("record")
                        .literal("status")
                        .permission(PERMISSION)
                        .optional("target", StringParser.stringParser(), RECORDED_PLAYER_SUGGESTIONS)
                        .handler(this::showStatus));

        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .literal("record")
                        .literal("save")
                        .permission(PERMISSION)
                        .required("target", StringParser.stringParser(), RECORDED_PLAYER_SUGGESTIONS)
                        .handler(context -> stopRecording(context.sender(), context.get("target"), "save")));

        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .literal("record")
                        .literal("mark-replay")
                        .permission(PERMISSION)
                        .required("target", StringParser.stringParser(), RECORDED_PLAYER_SUGGESTIONS)
                        .required("label", StringParser.stringParser(), CommandUtils.fromStrings("cheat", "legit", "unknown"))
                        .optional("evidence", StringParser.greedyStringParser())
                        .handler(this::markReplay));

        commandManager.command(
                commandManager.commandBuilder("watchneko")
                        .literal("record")
                        .literal("stop")
                        .permission(PERMISSION)
                        // A name, not a player selector: the player may well have disconnected, and the
                        // whole point of stop is that an interrupted recording can still be resolved.
                        .required("target", StringParser.stringParser(), RECORDED_PLAYER_SUGGESTIONS)
                        .required("action", StringParser.stringParser(), ACTION_SUGGESTIONS)
                        .handler(this::handleStop));
    }

    private void handleStart(final @NonNull CommandContext<Sender> context, final boolean localReplay) {
        final Sender sender = context.sender();
        final PlatformPlayer target = resolveTarget(context, sender);
        if (target == null) {
            return;
        }

        final Optional<Label> label = parseLabel(context.getOrDefault("label", "legit"));
        if (label.isEmpty()) {
            sender.sendMessage(Component.text("Label must be 'cheat' or 'legit'.", NamedTextColor.RED));
            return;
        }

        final String minutes = context.getOrDefault("minutes", null);
        final long combatTarget = minutes == null ? 0 : parseCombatMinutes(minutes);
        if (combatTarget < 0) {
            sender.sendMessage(Component.text("Enter a positive number of effective combat minutes, for example 10 or 2.5.",
                    NamedTextColor.RED));
            return;
        }

        final CloudGateway gateway = CloudGateway.current();
        if (!localReplay && gateway == null) {
            sender.sendMessage(Component.text(
                    "Cloud is not available, so nothing could be recorded or uploaded.",
                    NamedTextColor.RED));
            return;
        }

        final UUID uuid = target.getUniqueId();
        final String sessionId = "rs-" + UUID.randomUUID();
        final RecordingSession.Metadata metadata = localReplay ? replayMetadata(context, uuid) : null;

        final Optional<RecordingSession> started =
                RecordingSessions.start(uuid, target.getName(), label.get(), sessionId,
                        gateway == null ? 1 : gateway.featureVersion(), localReplay, metadata, combatTarget);

        if (started.isEmpty()) {
            final String state = RecordingSessions.active(uuid)
                    .filter(RecordingSession::isClosed)
                    .map(session -> "has a stopped recording of " + session.size()
                            + " samples that has not been uploaded or discarded yet; resolve it first")
                    .orElse("is already being recorded; stop that session first");
            sender.sendMessage(Component.text(target.getName() + " " + state + ".", NamedTextColor.RED));
            return;
        }

        sender.sendMessage(Component.text()
                .append(Component.text(localReplay ? "Recording local replay for " : "Recording ", NamedTextColor.GRAY))
                .append(Component.text(target.getName(), NamedTextColor.AQUA))
                .append(Component.text(" as ", NamedTextColor.GRAY))
                .append(Component.text(label.get().name().toLowerCase(Locale.ROOT), NamedTextColor.YELLOW))
                .append(Component.text(". Session " + sessionId, NamedTextColor.GRAY))
                .append(combatTarget > 0
                        ? Component.text(". Auto-save after " + formatTime(combatTarget) + " of effective combat.", NamedTextColor.GREEN)
                        : Component.empty())
                .append(!localReplay && cloudHasNoModel()
                        ? Component.text(
                                " (no model published yet; samples are being collected as training data)",
                                NamedTextColor.GRAY)
                        : Component.empty())
                .build());
        if (combatTarget > 0) {
            scheduleAutoSave(sender, started.orElseThrow());
        }
    }

    private static long parseCombatMinutes(final String minutes) {
        try {
            final double nanos = Double.parseDouble(minutes) * TimeUnit.MINUTES.toNanos(1);
            return nanos >= 1 && nanos < Long.MAX_VALUE ? Math.round(nanos) : -1;
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    private void showStatus(final CommandContext<Sender> context) {
        final Sender sender = context.sender();
        final String player = context.getOrDefault("target", null);
        final List<RecordingSession> sessions = player == null
                ? RecordingSessions.all().stream().sorted(Comparator.comparing(RecordingSession::playerName,
                        String.CASE_INSENSITIVE_ORDER)).toList()
                : RecordingSessions.findByName(player).stream().toList();
        if (sessions.isEmpty()) {
            sender.sendMessage(Component.text(player == null ? "No recordings to show." : "No recording for " + player + ".",
                    NamedTextColor.GRAY));
            return;
        }
        final long now = System.nanoTime();
        for (RecordingSession session : sessions) {
            final String state = session.isResolving() ? "saving or uploading"
                    : session.isClosed() ? "stopped" : session.isPaused() ? "paused" : "recording";
            final String progress = session.localReplay()
                    ? formatTime(session.effectiveCombatNanos(now))
                        + (session.targetCombatNanos() > 0 ? " / " + formatTime(session.targetCombatNanos()) : "")
                        + " effective combat, " + session.readyWindowCount() + " complete windows"
                    : session.size() + " cloud samples";
            sender.sendMessage(Component.text(session.playerName() + " · " + state + " · " + progress, NamedTextColor.GRAY));
        }
    }

    private static String formatTime(final long nanos) {
        final long seconds = TimeUnit.NANOSECONDS.toSeconds(nanos);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private void scheduleAutoSave(final Sender sender, final RecordingSession session) {
        final var api = WatchNekoAPI.INSTANCE;
        final AtomicReference<TaskHandle> timer = new AtomicReference<>();
        try {
            timer.set(api.getScheduler().getAsyncScheduler().runAtFixedRate(api.getGrimPlugin(), () -> {
                final TaskHandle task = timer.get();
                if (task == null) {
                    return;
                }
                if (session.isClosed() || RecordingSessions.active(session.player()).orElse(null) != session) {
                    task.cancel();
                    return;
                }
                if (!session.beginUpload()) {
                    return;
                }
                boolean saving = false;
                try {
                    final long now = System.nanoTime();
                    final boolean reached = session.closeIfCombatTargetReached(now);
                    if (reached || session.closeIfCapacityReached(now)) {
                        task.cancel();
                        sender.sendMessage(Component.text(reached
                                ? "Effective combat goal reached for " + session.playerName() + ". Saving replay."
                                : "Replay event limit reached for " + session.playerName() + ". Saving the recorded portion.",
                                reached ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
                        save(sender, session);
                        saving = true;
                    }
                } finally {
                    if (!saving) {
                        session.endUpload();
                    }
                }
            }, 250, 250, TimeUnit.MILLISECONDS));
        } catch (RuntimeException error) {
            sender.sendMessage(Component.text("Could not schedule auto-save. Use /watchneko record save "
                    + session.playerName() + " to save manually. " + describeError(error), NamedTextColor.RED));
        }
    }

    private RecordingSession.Metadata replayMetadata(final CommandContext<Sender> context, final UUID player) {
        final var api = WatchNekoAPI.INSTANCE;
        final var data = api.getPlayerDataManager().getPlayer(player);
        final String configuredServer = api.getConfigManager().getConfig().getStringElse("AnalysisA.cloud.server-id", "");
        final String server = context.getOrDefault("server", configuredServer).strip();
        final String match = context.getOrDefault("match", "").strip();
        return new RecordingSession.Metadata(server.isEmpty() ? null : server, match.isEmpty() ? null : match,
                api.getExternalAPI().getGrimVersion(), data == null ? null : data.getClientVersion().name(),
                PacketEvents.getAPI().getServerManager().getVersion().name());
    }

    private void markReplay(final CommandContext<Sender> context) {
        final Sender sender = context.sender();
        final String label = context.<String>get("label").toLowerCase(Locale.ROOT);
        if (parseLabel(label).isEmpty() && !label.equals("unknown")) {
            sender.sendMessage(Component.text("Label must be 'cheat', 'legit' or 'unknown'.", NamedTextColor.RED));
            return;
        }
        final String player = context.get("target");
        final String evidence = context.getOrDefault("evidence", null);
        if (RecordingSessions.findByName(player).filter(session -> session.markLabel(label, evidence)).isPresent()) {
            sender.sendMessage(Component.text("Marked " + player + " as " + label + ".", NamedTextColor.GREEN));
        } else {
            sender.sendMessage(Component.text("No open local replay for " + player + ".", NamedTextColor.RED));
        }
    }

    /** Whether the gateway in effect is the cold start: reachable, but nothing published to classify with. */
    private static boolean cloudHasNoModel() {
        final CloudGateway gateway = CloudGateway.current();
        return gateway != null && !gateway.canInfer();
    }

    private void handleStop(final @NonNull CommandContext<Sender> context) {
        stopRecording(context.sender(), context.get("target"), context.<String>get("action").toLowerCase(Locale.ROOT));
    }

    private void stopRecording(final Sender sender, final String name, final String action) {

        // Validate before touching the session. A mistyped action must not cost the admin their recording.
        if (!action.equals("upload") && !action.equals("save") && !action.equals("discard")) {
            sender.sendMessage(Component.text(
                    "Action must be 'upload', 'save' or 'discard'.", NamedTextColor.RED));
            return;
        }

        // Keyed by the player being recorded, not by whoever ran the command: an admin recording someone
        // else must still be able to end that session. Matched by name rather than by selector so this works
        // after the player has disconnected — otherwise a recording whose player never returns could never
        // be ended, and its samples would sit in memory until the plugin restarts.
        final Optional<RecordingSession> found = RecordingSessions.findByName(name);
        if (found.isEmpty()) {
            sender.sendMessage(Component.text(
                    name + " is not being recorded.", NamedTextColor.RED));
            return;
        }

        final RecordingSession session = found.get();
        if (!action.equals("discard") && session.localReplay() != action.equals("save")) {
            sender.sendMessage(Component.text(session.localReplay() ? "Use 'save' for a local replay."
                    : "Use 'upload' for a cloud recording.", NamedTextColor.RED));
            return;
        }
        if (session.localReplay()) {
            stopReplay(sender, session, action.equals("discard"));
            return;
        }
        // Closing freezes the sample set. It is idempotent, so running stop again after a failed upload
        // closes an already-closed session and retries the very same samples.
        session.close();

        if (action.equals("discard")) {
            RecordingSessions.stopIfCurrent(session.player(), session);
            sender.sendMessage(Component.text(
                    "Discarded " + session.size() + " samples from " + session.playerName()
                            + describeInterruptions(session) + ".",
                    NamedTextColor.GRAY));
            return;
        }

        upload(sender, session);
    }

    private void stopReplay(final Sender sender, final RecordingSession session, final boolean discard) {
        if (!session.beginUpload()) {
            sender.sendMessage(Component.text("This replay is already being saved or discarded.", NamedTextColor.RED));
            return;
        }
        boolean saving = false;
        try {
            if (RecordingSessions.active(session.player()).orElse(null) != session) {
                sender.sendMessage(Component.text("This replay has already been resolved.", NamedTextColor.RED));
                return;
            }
            session.close();
            if (discard) {
                RecordingSessions.stopIfCurrent(session.player(), session);
                sender.sendMessage(Component.text(
                        "Discarded the replay of " + session.playerName() + ".", NamedTextColor.GRAY));
                return;
            }
            if (session.size() == 0) {
                sender.sendMessage(Component.text(
                        "No replay events were captured. Discard this stopped replay and check that AnalysisA can "
                                + "record the player before starting again.",
                        NamedTextColor.RED));
                return;
            }
            save(sender, session);
            saving = true;
        } finally {
            if (!saving) {
                session.endUpload();
            }
        }
    }

    private void save(final Sender sender, final RecordingSession session) {
        final var folder = WatchNekoAPI.INSTANCE.getGrimPlugin().getDataFolder().toPath();
        CompletableFuture.supplyAsync(() -> {
            try {
                return ReplayRecording.save(folder, session);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }).whenComplete((path, error) -> {
            try {
                if (error != null) {
                    sender.sendMessage(Component.text("Replay kept for retry. " + describeError(error),
                            NamedTextColor.RED));
                    return;
                }
                RecordingSessions.stopIfCurrent(session.player(), session);
                sender.sendMessage(Component.text("Saved analysis-replays/" + path.getFileName(), NamedTextColor.GREEN));
                final int droppedEvents = session.droppedEvents();
                if (droppedEvents > 0) {
                    sender.sendMessage(Component.text("The event limit dropped " + droppedEvents
                            + " replay events. Replay evaluation requires a recording without event loss.",
                            NamedTextColor.YELLOW));
                }
                if (session.readyWindowCount() == 0) {
                    sender.sendMessage(Component.text("This recording contains zero complete attack windows.",
                            NamedTextColor.YELLOW));
                }
            } finally {
                session.endUpload();
            }
        });
    }

    /**
     * Uploads a closed session, keeping it in the registry unless the upload succeeds.
     *
     * <p>The samples are the expensive part — they cannot be re-recorded, because the moment has passed.
     * A failed upload therefore changes nothing: the admin fixes whatever was wrong and runs the same
     * command again.
     */
    private void upload(final @NonNull Sender sender, final RecordingSession session) {
        final CloudGateway gateway = CloudGateway.current();
        if (gateway == null) {
            sender.sendMessage(Component.text(
                    "Cloud is not available; " + session.size() + " samples from " + session.playerName()
                            + " are kept. Fix the cloud settings, then run this command again to retry.",
                    NamedTextColor.RED));
            return;
        }

        if (!session.beginUpload()) {
            sender.sendMessage(Component.text(
                    "An upload of " + session.playerName() + "'s samples is already in flight.",
                    NamedTextColor.RED));
            return;
        }

        sender.sendMessage(Component.text(
                "Uploading " + session.size() + " samples from " + session.playerName()
                        + describeInterruptions(session) + "...",
                NamedTextColor.GRAY));

        gateway.uploadAsync(session.sessionId(), session.label(), session.samples(), session.featureVersion())
                .whenComplete((result, error) -> {
                    session.endUpload();
                    if (error != null) {
                        // Kept, not dropped: the admin can retry the same batch with the same command.
                        sender.sendMessage(Component.text(
                                "Upload failed; " + session.size() + " samples from "
                                        + session.playerName() + " are kept. Run "
                                        + "'/watchneko record stop " + session.playerName() + " upload'"
                                        + " again to retry. Cause: " + describeError(error),
                                NamedTextColor.RED));
                        return;
                    }
                    // Only now is the recording resolved and safe to forget. Conditional on identity: an
                    // admin who discarded this session and started a new recording for the same player
                    // must not lose that new recording to this late callback.
                    RecordingSessions.stopIfCurrent(session.player(), session);
                    sender.sendMessage(describe(result, session));
                });
    }

    /** The most useful part of a failed upload's cause, without the wrapper noise. */
    private static String describeError(final Throwable error) {
        final Throwable cause = error.getCause() != null ? error.getCause() : error;
        return cause.getClass().getSimpleName()
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
    }

    /**
     * Says whether the recording was interrupted, so an admin can decide to discard it before uploading.
     *
     * <p>A recording that spans a disconnect is still valid training data — each sample stands on its own —
     * but it is not the continuous run the admin thought they were making, and they should know.
     */
    private static String describeInterruptions(final RecordingSession session) {
        if (session.interruptions() == 0) {
            return "";
        }
        return " (interrupted " + session.interruptions() + " time"
                + (session.interruptions() == 1 ? "" : "s") + " by disconnects)";
    }

    private static Component describe(final SampleUploadResult result, final RecordingSession session) {
        return Component.text()
                .append(Component.text("Uploaded ", NamedTextColor.GRAY))
                .append(Component.text(String.valueOf(result.accepted()), NamedTextColor.GREEN))
                .append(Component.text(" samples for ", NamedTextColor.GRAY))
                .append(Component.text(session.playerName(), NamedTextColor.AQUA))
                .append(Component.text(" as ", NamedTextColor.GRAY))
                .append(Component.text(session.label().name().toLowerCase(Locale.ROOT), NamedTextColor.YELLOW))
                .append(Component.text(
                        result.rejected() > 0 ? " (" + result.rejected() + " rejected)" : "",
                        NamedTextColor.RED))
                .build();
    }

    private static PlatformPlayer resolveTarget(
            final @NonNull CommandContext<Sender> context, final Sender sender) {
        final PlayerSelector selector = context.getOrDefault("target", null);
        if (selector == null) {
            return null;
        }
        final PlatformPlayer target = selector.getSinglePlayer().getPlatformPlayer();
        if (target == null) {
            sender.sendMessage(Component.text("That player is not on this server.", NamedTextColor.RED));
            return null;
        }
        return target;
    }

    private static Optional<Label> parseLabel(final String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "cheat" -> Optional.of(Label.CHEAT);
            case "legit" -> Optional.of(Label.LEGIT);
            default -> Optional.empty();
        };
    }
}
