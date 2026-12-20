package cc.watchneko.cloud;


import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The recording sessions currently in progress, one per player.
 *
 * <p>Shared between the command that starts and stops a session and the check that feeds it, so it is a
 * single process-wide registry rather than something owned by either side.
 *
 * <p>A second session for a player who is already being recorded is refused; the existing session remains
 * active.
 */
public final class RecordingSessions {

    private static final Map<UUID, RecordingSession> ACTIVE = new ConcurrentHashMap<>();

    private RecordingSessions() {
    }

    /**
     * Starts recording a player, or returns empty when one is already running for them.
     */
    public static Optional<RecordingSession> start(
            final UUID player, final String playerName, final Label label, final String sessionId) {
        return start(player, playerName, label, sessionId, 1, false);
    }

    public static Optional<RecordingSession> start(final UUID player, final String playerName, final Label label,
            final String sessionId, final int version, final boolean localReplay) {
        return start(player, playerName, label, sessionId, version, localReplay, null);
    }

    public static Optional<RecordingSession> start(final UUID player, final String playerName, final Label label,
            final String sessionId, final int version, final boolean localReplay, final RecordingSession.Metadata metadata) {
        return start(player, playerName, label, sessionId, version, localReplay, metadata, 0);
    }

    public static Optional<RecordingSession> start(final UUID player, final String playerName, final Label label,
            final String sessionId, final int version, final boolean localReplay, final RecordingSession.Metadata metadata,
            final long targetCombatNanos) {
        final RecordingSession session = new RecordingSession(sessionId, player, playerName, label, version, localReplay,
                metadata, targetCombatNanos);
        return ACTIVE.putIfAbsent(player, session) == null
                ? Optional.of(session)
                : Optional.empty();
    }

    /**
     * Ends a player's session and hands it back, or empty when they were not being recorded.
     *
     * <p>Called only once the samples are uploaded or discarded. Stopping the recording is
     * {@link RecordingSession#close()}, which keeps the session in the registry so a failed upload can be
     * retried.
     */
    public static Optional<RecordingSession> stop(final UUID player) {
        RecordingSession removed = ACTIVE.remove(player);
        if (removed != null && removed.localReplay()) ReplayMatches.releaseFinished(player);
        return Optional.ofNullable(removed);
    }

    /**
     * Ends a player's session only if it is still the one the caller resolved.
     *
     * <p>The upload completion callback runs later on another thread; by then the admin may have discarded
     * this session and started a new recording for the same player, which must not be removed.
     *
     * @return whether this exact session was still the registered one
     */
    public static boolean stopIfCurrent(final UUID player, final RecordingSession session) {
        if (!ACTIVE.remove(player, session)) return false;
        if (session.localReplay()) ReplayMatches.releaseFinished(player);
        return true;
    }

    public static Optional<RecordingSession> active(final UUID player) {
        return Optional.ofNullable(ACTIVE.get(player));
    }

    /** Pauses a player's session because they left. No-op when they were not being recorded. */
    public static void pause(final UUID player) {
        active(player).ifPresent(RecordingSession::pause);
    }

    /** Resumes a player's session because they came back. No-op when they were not being recorded. */
    public static void resume(final UUID player) {
        active(player).ifPresent(RecordingSession::resume);
    }

    /**
     * Finds a session by the player's name.
     *
     * <p>Lets {@code record stop} work when the player is offline: a player selector cannot resolve a
     * disconnected player, so the session could otherwise never be ended.
     */
    public static Optional<RecordingSession> findByName(final String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        final String wanted = name.trim();
        return ACTIVE.values().stream()
                .filter(session -> session.playerName().equalsIgnoreCase(wanted))
                .findFirst();
    }

    /** Every session currently in progress, paused ones included. */
    public static java.util.List<RecordingSession> all() {
        return java.util.List.copyOf(ACTIVE.values());
    }

    public static boolean isRecording(final UUID player) {
        return ACTIVE.containsKey(player);
    }

    /** Forgets every session, e.g. when the plugin disables. Samples are not uploaded. */
    public static void clear() {
        ACTIVE.clear();
        ReplayMatches.clear();
    }
}
