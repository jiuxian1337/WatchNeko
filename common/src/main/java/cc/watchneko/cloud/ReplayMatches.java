package cc.watchneko.cloud;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Assigns recording match IDs to observed one-on-one encounters. */
public final class ReplayMatches {
    private static final Map<String, Participant> PARTICIPANTS = new HashMap<>();
    private static final long STALE_RETENTION = TimeUnit.MINUTES.toNanos(1);
    private static long lastSweep;

    private ReplayMatches() {
    }

    /**
     * Returns the shared ID for an observed player pair. Callers supply a resolved player target.
     */
    public static synchronized String observe(final UUID attacker, final String targetKey, final long now) {
        final String attackerKey = RecordingSession.playerKey(attacker);
        if (attackerKey == null || targetKey == null || targetKey.isBlank() || attackerKey.equals(targetKey)) {
            return null;
        }

        if (now - lastSweep >= STALE_RETENTION || PARTICIPANTS.isEmpty()) {
            // Keep timestamps briefly after an opponent change. Live matches have no idle timeout.
            PARTICIPANTS.values().removeIf(p -> p.match == null && now - p.lastObservation >= STALE_RETENTION);
            lastSweep = now;
        }
        final Participant previousAttacker = PARTICIPANTS.get(attackerKey);
        final Participant previousTarget = PARTICIPANTS.get(targetKey);
        if (isStale(previousAttacker, now) || isStale(previousTarget, now)) {
            return null;
        }

        final Participant first = PARTICIPANTS.computeIfAbsent(attackerKey, key -> new Participant(now));
        final Participant second = PARTICIPANTS.computeIfAbsent(targetKey, key -> new Participant(now));
        Match match = first.match;
        if (match == null || match != second.match) {
            endMatch(first.match, now);
            endMatch(second.match, now);
            match = new Match("match-" + UUID.randomUUID(), first, second);
            first.match = match;
            second.match = match;
        }
        first.lastObservation = now;
        second.lastObservation = now;
        return match.id();
    }

    public static synchronized void clear() {
        PARTICIPANTS.clear();
    }

    static synchronized void releaseFinished(UUID player) {
        Participant finished = PARTICIPANTS.get(RecordingSession.playerKey(player));
        boolean recording = false;
        for (RecordingSession session : RecordingSessions.all()) {
            if (!session.localReplay() || session.isClosed()) continue;
            recording = true;
            if (finished == null || finished.match == null) return;
            Participant participant = PARTICIPANTS.get(RecordingSession.playerKey(session.player()));
            if (participant != null && participant.match == finished.match) return;
        }
        if (!recording) {
            PARTICIPANTS.clear();
        } else if (finished != null) {
            // Release the ID but retain the timestamps until the next sweep.
            endMatch(finished.match, finished.lastObservation);
        }
    }

    private static boolean isStale(final Participant participant, final long now) {
        return participant != null && now - participant.lastObservation < 0;
    }

    private static void endMatch(final Match match, final long now) {
        if (match != null) {
            // Retain each participant's timestamp so a delayed attack cannot reopen this encounter.
            match.first().match = null;
            match.second().match = null;
            match.first().lastObservation = now;
            match.second().lastObservation = now;
        }
    }

    private static final class Participant {
        private long lastObservation;
        private Match match;

        private Participant(final long now) {
            lastObservation = now;
        }
    }

    private record Match(String id, Participant first, Participant second) {
    }
}
