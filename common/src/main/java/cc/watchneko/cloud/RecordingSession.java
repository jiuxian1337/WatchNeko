package cc.watchneko.cloud;

import cc.watchneko.analysis.AttackTargetGeometry;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * One admin's recording of one player, from the moment it starts to the moment it is uploaded or thrown away.
 *
 * <p>The label is fixed when the session starts, not afterwards. That is the whole point of recording this
 * way: the admin knows what they are about to record — a known cheat client, or a known clean player — and
 * saying so up front is what removes the "sort the JSON files into folders later" step that the previous
 * implementation depended on and nobody ever did.
 *
 * <p>A session holds samples in memory and does nothing with them until it is resolved. Nothing leaves the
 * server until an admin explicitly uploads, which is why discarding a bad recording is free.
 *
 * <p><b>Stopping is not the same as resolving.</b> {@link #close()} freezes the sample set when the admin
 * asks to stop, but the session stays in the registry until an upload actually succeeds or the admin
 * discards it. A failed upload — a network blip, a bad key, a bug in the serializer — must not destroy
 * minutes of recording; the admin runs {@code record stop <player> upload} again and the same samples are
 * retried. Samples arriving after the close are refused rather than appended, so what gets uploaded is
 * exactly what the admin stopped.
 */
public final class RecordingSession {
    private static final int MAX_REPLAY_EVENTS = 400_000;
    private static final long DAMAGE_MATCH_NANOS = 250_000_000L;
    private static final long COMBAT_WINDOW_NANOS = 5_000_000_000L;

    public record Metadata(String serverId, String matchId, String pluginVersion, String clientVersion, String serverVersion) {}
    record ReplayMetadata(String recordedAt, String serverId, String matchId, String sourceId, String pluginVersion,
                          String clientVersion, String serverVersion) {}
    public record Point(double x, double y, double z) {}
    public record Bounds(Point min, Point max) {}
    public record AttackContext(int targetEntityId, String targetKey, String targetType, Point attackerEye,
                                Bounds targetPosition, Bounds targetHitbox) {}
    public record Movement(String packetType, boolean hasPosition, boolean hasLook, boolean onGround,
                           Double x, Double y, Double z, Float yaw, Float pitch) {}
    record Damage(int targetEntityId, String targetKey, String targetType, String cause, boolean cancelled,
                  Double finalDamage, Long attackEventId, String association) {}
    record LabelMark(long elapsedNanos, String label, String evidence) {}
    record ReplayEvent(long eventId, String kind, String segment, long elapsedNanos, Long sequence,
                       Float deltaYaw, Float deltaPitch, AttackTargetGeometry targetGeometry, Long clientTick,
                       Integer serverTick, Movement movement, AttackContext attack, Damage damage, String matchId) {}
    private record RecentAttack(long eventId, long at, int serverTick, AttackContext target) {}

    record Replay(int schema_version, ReplayMetadata metadata, String session_id, String player_key, Label label, long duration_nanos,
                  int dropped_events, boolean recorded_window_readiness, Map<String, Long> segment_ends,
                  List<LabelMark> labelMarks, List<ReplayEvent> events) {}

    private final String sessionId;
    private final UUID player;
    private final String playerName;
    private final Label label;
    private final int featureVersion;
    private final List<ReplayEvent> events;
    private final ReplayMetadata metadata;
    private final List<LabelMark> labelMarks = new ArrayList<>();
    private final Map<String, Long> segmentEnds = new LinkedHashMap<>();
    private final ArrayDeque<RecentAttack> recentAttacks = new ArrayDeque<>();
    private final LongSupplier nanoTime;
    private final long startedAt;
    private final long targetCombatNanos;
    private final List<FeatureSample> samples = new ArrayList<>();
    private final AtomicInteger interruptions = new AtomicInteger();
    private final AtomicBoolean uploading = new AtomicBoolean();
    private volatile boolean paused;
    private volatile boolean closed;
    private long stoppedAt;
    private int droppedEvents;
    private int readyWindows;
    private long firstEventInSegment;
    private long latestEventInSegment;
    private boolean knownLabel;
    private long combatNanos;
    private long combatAccountedAt;
    private long combatUntil;
    private long observedCombatNanos;
    private long automaticEnd = -1;

    public RecordingSession(
            final String sessionId, final UUID player, final String playerName, final Label label) {
        this(sessionId, player, playerName, label, 1, false);
    }

    public RecordingSession(final String sessionId, final UUID player, final String playerName, final Label label,
                            final int featureVersion, final boolean localReplay) {
        this(sessionId, player, playerName, label, featureVersion, localReplay, null);
    }

    RecordingSession(final String sessionId, final UUID player, final String playerName, final Label label,
                     final int featureVersion, final boolean localReplay, final Metadata environment) {
        this(sessionId, player, playerName, label, featureVersion, localReplay, environment, 0);
    }

    RecordingSession(final String sessionId, final UUID player, final String playerName, final Label label,
                     final int featureVersion, final boolean localReplay, final Metadata environment,
                     final long targetCombatNanos) {
        this(sessionId, player, playerName, label, featureVersion, localReplay, environment, targetCombatNanos,
                System::nanoTime);
    }

    RecordingSession(final String sessionId, final UUID player, final String playerName, final Label label,
                     final int featureVersion, final boolean localReplay, final Metadata environment,
                     final long targetCombatNanos, final LongSupplier nanoTime) {
        if (targetCombatNanos < 0 || (!localReplay && targetCombatNanos != 0)) {
            throw new IllegalArgumentException("An automatic combat target requires a local replay");
        }
        this.sessionId = sessionId;
        this.player = player;
        this.playerName = playerName;
        this.label = label;
        this.knownLabel = label != null;
        this.targetCombatNanos = targetCombatNanos;
        this.nanoTime = nanoTime;
        this.startedAt = nanoTime.getAsLong();
        CloudContract.featureDimensions(featureVersion);
        this.featureVersion = featureVersion;
        this.events = localReplay ? new ArrayList<>() : null;
        this.metadata = localReplay ? new ReplayMetadata(Instant.now().toString(),
                environment == null ? null : environment.serverId(), environment == null ? null : environment.matchId(),
                sessionId, environment == null ? null : environment.pluginVersion(),
                environment == null ? null : environment.clientVersion(), environment == null ? null : environment.serverVersion()) : null;
    }

    /**
     * Adds a sample, unless the session is paused or closed.
     *
     * <p>A paused session is one whose player has left the server. Nothing would arrive while they are gone
     * anyway, so the guard is defensive rather than load-bearing — but it makes the invariant explicit: a
     * paused recording never grows. A closed session has already been stopped; growing it after that would
     * upload samples the admin never saw the count of.
     *
     * @return whether the sample was accepted into this session
     */
    public synchronized boolean addSample(final double[] features) {
        if (paused || closed || localReplay()) {
            return false;
        }
        if (features.length != CloudContract.featureDimensions(featureVersion)) {
            throw new IllegalArgumentException("Feature version changed during recording");
        }
        samples.add(new FeatureSample(
                SampleIdentity.forRecording(playerName, sessionId, samples.size() + 1L), playerName, features));
        return true;
    }

    public int featureVersion() {
        return featureVersion;
    }

    public boolean localReplay() {
        return events != null;
    }

    public void recordAttack(final String segment, final long now, final long sequence) {
        recordAttack(segment, now, sequence, null);
    }

    public synchronized void recordAttack(final String segment, final long now, final long sequence,
                                          final AttackTargetGeometry targetGeometry) {
        recordAttack(segment, now, sequence, targetGeometry, null, null);
    }

    public synchronized void recordAttack(final String segment, final long now, final long sequence,
                                          final AttackTargetGeometry geometry, final Integer serverTick,
                                          final AttackContext target) {
        if (recordEvent("attack", segment, now, sequence, null, null, geometry, null, serverTick, null, target, null)
                && target != null && serverTick != null) {
            while (!recentAttacks.isEmpty() && now - recentAttacks.peekFirst().at() > DAMAGE_MATCH_NANOS) {
                recentAttacks.removeFirst();
            }
            recentAttacks.addLast(new RecentAttack(events.size(), now, serverTick, target));
        }
    }

    public void recordRotation(final String segment, final long now, final long sequence, final float yaw, final float pitch) {
        recordRotation(segment, now, sequence, yaw, pitch, null);
    }

    public synchronized void recordRotation(final String segment, final long now, final long sequence,
                                            final float yaw, final float pitch, final Long clientTick) {
        if (Float.isFinite(yaw) && Float.isFinite(pitch)) {
            recordEvent("rotation", segment, now, sequence, yaw, pitch, null, clientTick, null, null, null, null);
        }
    }

    public synchronized void recordMovement(final String segment, final long now, final int serverTick,
                                             final Long clientTick, final Movement movement) {
        recordEvent("movement", segment, now, null, null, null, null, clientTick, serverTick, movement, null, null);
    }

    public synchronized void recordDamage(final long now, final int serverTick, final int targetEntityId,
                                          final UUID targetUuid, final String targetType, final String cause,
                                          final boolean cancelled, final double finalDamage) {
        if (events == null || events.isEmpty() || closed || paused || now - startedAt < firstEventInSegment) {
            return;
        }
        final String segment = events.get(events.size() - 1).segment();
        final String key = playerKey(targetUuid);
        RecentAttack match = null;
        boolean ambiguous = false;
        if ("ENTITY_ATTACK".equals(cause)) {
            for (RecentAttack attack : recentAttacks) {
                final long age = now - attack.at();
                final int tickGap = serverTick - attack.serverTick();
                final AttackContext target = attack.target();
                final boolean sameTarget = key != null && target.targetKey() != null
                        ? key.equals(target.targetKey()) : target.targetEntityId() == targetEntityId;
                if (sameTarget && age >= 0 && age <= DAMAGE_MATCH_NANOS && tickGap >= 0 && tickGap <= 2) {
                    if (match != null) {
                        ambiguous = true;
                        break;
                    }
                    match = attack;
                }
            }
        }
        final Long eventId = match != null && !ambiguous ? match.eventId() : null;
        final Damage damage = new Damage(targetEntityId, key, targetType, cause, cancelled,
                Double.isFinite(finalDamage) ? finalDamage : null, eventId,
                ambiguous ? "ambiguous" : eventId == null ? "unmatched" : "matched");
        if (recordEvent("damage", segment, now, null, null, null, null, null, serverTick, null, null, damage)
                && eventId != null) {
            recentAttacks.remove(match);
        }
    }

    public synchronized void recordWindowReady(final String segment, final long now, final long sequence) {
        if (recordEvent("window_ready", segment, now, sequence, null, null, null, null, null, null, null, null)) {
            readyWindows++;
        }
    }

    /** Records the cutoff for replies associated with a segment, including a final disconnect. */
    public synchronized void recordSegmentEnd(final String segment, final long now) {
        if (events == null || closed || events.isEmpty()) {
            return;
        }
        final ReplayEvent last = events.get(events.size() - 1);
        if (segment.equals(last.segment())) {
            final long end = Math.max(latestEventInSegment, elapsed(now));
            if (!withinAutomaticEnd(end)) {
                return;
            }
            accountCombatThrough(end);
            observedCombatNanos = combatNanos;
            combatUntil = 0;
            segmentEnds.putIfAbsent(segment, end);
            recentAttacks.clear();
        }
    }

    public synchronized int droppedEvents() {
        return droppedEvents;
    }

    public synchronized int readyWindowCount() {
        return readyWindows;
    }

    public synchronized boolean markLabel(final String value, final String evidence) {
        if (events == null || closed || automaticEnd >= 0) {
            return false;
        }
        final long at = elapsed(nanoTime.getAsLong());
        accountCombatThrough(at);
        knownLabel = "legit".equals(value) || "cheat".equals(value);
        labelMarks.add(new LabelMark(at, value, evidence));
        return true;
    }

    private boolean recordEvent(final String kind, final String segment, final long now, final Long sequence,
                                final Float yaw, final Float pitch, final AttackTargetGeometry targetGeometry,
                                final Long clientTick, final Integer serverTick, final Movement movement,
                                final AttackContext attack, final Damage damage) {
        if (events == null || paused || closed || segmentEnds.containsKey(segment)) {
            return false;
        }
        final long elapsed = elapsed(now);
        final boolean newSegment = events.isEmpty() || !segment.equals(events.get(events.size() - 1).segment());
        if (newSegment && automaticEnd < 0) {
            combatNanos = observedCombatNanos;
            combatUntil = 0;
        }
        if (!withinAutomaticEnd(elapsed)) {
            return false;
        }
        if (events.size() >= MAX_REPLAY_EVENTS) {
            droppedEvents++;
            return false;
        }
        if (newSegment) {
            accountCombatThrough(elapsed);
            combatUntil = 0;
            firstEventInSegment = elapsed;
            latestEventInSegment = elapsed;
            recentAttacks.clear();
        }
        latestEventInSegment = Math.max(latestEventInSegment, elapsed);
        final String matchId = attack != null && "player".equals(attack.targetType())
                ? ReplayMatches.observe(player, attack.targetKey(), now) : null;
        events.add(new ReplayEvent(events.size() + 1L, kind, segment, elapsed, sequence, yaw, pitch,
                targetGeometry, clientTick, serverTick, movement, attack, damage, matchId));
        if ("attack".equals(kind)) {
            accountCombatThrough(elapsed);
            combatUntil = Math.max(combatUntil, elapsed + COMBAT_WINDOW_NANOS);
        }
        if (targetCombatNanos > 0 && events.size() == MAX_REPLAY_EVENTS) {
            accountCombatThrough(latestEventInSegment);
            observedCombatNanos = combatNanos;
            automaticEnd = latestEventInSegment;
        } else if (withinAutomaticEnd(latestEventInSegment + 1)) {
            observedCombatNanos = combatNanos + pendingCombatNanos(latestEventInSegment + 1);
        }
        return true;
    }

    private long elapsed(final long now) {
        return Math.max(0, now - startedAt);
    }

    private long pendingCombatNanos(final long at) {
        return paused || !knownLabel ? 0 : Math.max(0, Math.min(at, combatUntil) - combatAccountedAt);
    }

    private void accountCombatThrough(final long at) {
        combatNanos += pendingCombatNanos(at);
        combatAccountedAt = Math.max(combatAccountedAt, at);
    }

    /**
     * Freezes admission at the exact target boundary. The caller that starts saving also closes the session.
     */
    private boolean withinAutomaticEnd(final long at) {
        if (automaticEnd >= 0) {
            return false;
        }
        if (targetCombatNanos > 0 && pendingCombatNanos(at) >= targetCombatNanos - combatNanos) {
            automaticEnd = combatAccountedAt + targetCombatNanos - combatNanos;
            accountCombatThrough(automaticEnd);
            observedCombatNanos = combatNanos;
            return false;
        }
        return true;
    }

    public long targetCombatNanos() {
        return targetCombatNanos;
    }

    /** Effective labelled combat time backed by captured events and explicit segment endings. */
    public synchronized long effectiveCombatNanos(final long now) {
        return observedCombatNanos;
    }

    public synchronized boolean closeIfCombatTargetReached(final long now) {
        if (closed || targetCombatNanos == 0) {
            return false;
        }
        if (automaticEnd < 0 || elapsed(now) < automaticEnd || observedCombatNanos < targetCombatNanos) {
            return false;
        }
        closeAt(automaticEnd);
        return true;
    }

    public synchronized boolean closeIfCapacityReached(final long now) {
        if (closed || targetCombatNanos == 0 || events.size() != MAX_REPLAY_EVENTS || elapsed(now) < automaticEnd) {
            return false;
        }
        closeAt(automaticEnd);
        return true;
    }

    synchronized Replay replay() {
        if (events == null || !closed) {
            throw new IllegalStateException("Stop the replay recording before saving it");
        }
        final List<ReplayEvent> ordered = new ArrayList<>(events);
        ordered.sort(Comparator.comparingLong(ReplayEvent::elapsedNanos));
        return new Replay(2, metadata, sessionId, playerKey(player), label,
                stoppedAt - startedAt, droppedEvents, true, new LinkedHashMap<>(segmentEnds), List.copyOf(labelMarks), ordered);
    }

    public static String playerKey(final UUID player) {
        return player == null ? null : UUID.nameUUIDFromBytes(("watchneko-replay:" + player)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * Freezes the session because the admin stopped recording.
     *
     * <p>Idempotent: a retry after a failed upload closes an already-closed session. The samples are
     * untouched, which is the whole point — stopping decides what the recording <em>is</em>, not what
     * happens to it.
     */
    public synchronized void close() {
        if (!closed) {
            final long at = elapsed(nanoTime.getAsLong());
            closeAt(automaticEnd >= 0 ? automaticEnd : at);
        }
    }

    private void closeAt(final long at) {
        if (automaticEnd >= 0 && !events.isEmpty()) {
            segmentEnds.putIfAbsent(events.get(events.size() - 1).segment(), at);
        }
        stoppedAt = startedAt + at;
        closed = true;
    }

    /** Whether the recording has been stopped. A closed session still holds its samples until resolved. */
    public boolean isClosed() {
        return closed;
    }

    /**
     * Claims the right to upload this session, so two {@code stop ... upload} commands in a row cannot send
     * the same batch twice.
     *
     * @return false when an upload is already in flight
     */
    public boolean beginUpload() {
        return uploading.compareAndSet(false, true);
    }

    public boolean isResolving() {
        return uploading.get();
    }

    /** Releases the upload claim, whether the attempt succeeded or failed. */
    public void endUpload() {
        uploading.set(false);
    }

    /**
     * Suspends the recording because the player left. The session survives, and {@link #resume()} picks it
     * back up — an admin should not have to re-run {@code record start} because someone disconnected.
     *
     * <p>Counts interruptions, so {@code record stop} can tell the admin their recording has a hole in it.
     */
    public synchronized void pause() {
        if (paused) {
            return;
        }
        final long at = elapsed(nanoTime.getAsLong());
        combatNanos = observedCombatNanos;
        combatAccountedAt = Math.max(combatAccountedAt, at);
        combatUntil = 0;
        paused = true;
        interruptions.incrementAndGet();
    }

    /** Resumes a paused recording, e.g. when the player reconnects. */
    public synchronized void resume() {
        paused = false;
    }

    public boolean isPaused() {
        return paused;
    }

    /** How many times the player left mid-recording. */
    public int interruptions() {
        return interruptions.get();
    }

    public String sessionId() {
        return sessionId;
    }

    public UUID player() {
        return player;
    }

    public String playerName() {
        return playerName;
    }

    public Label label() {
        return label;
    }

    public synchronized List<FeatureSample> samples() {
        return List.copyOf(samples);
    }

    public synchronized int size() {
        return events == null ? samples.size() : events.size();
    }
}
