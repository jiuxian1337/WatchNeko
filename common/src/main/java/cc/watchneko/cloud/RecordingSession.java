package cc.watchneko.cloud;

import cc.watchneko.analysis.AttackTargetGeometry;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
    private static final int MAX_REPLAY_EVENTS = 200_000;

    record ReplayEvent(String kind, String segment, long elapsed_nanos, long sequence,
                       float delta_yaw, float delta_pitch, AttackTargetGeometry targetGeometry, Long clientTick) {}

    record Replay(String session_id, String player_key, Label label, long duration_nanos,
                  int dropped_events, boolean recorded_window_readiness, List<ReplayEvent> events) {}

    private final String sessionId;
    private final UUID player;
    private final String playerName;
    private final Label label;
    private final int featureVersion;
    private final List<ReplayEvent> events;
    private final long startedAt = System.nanoTime();
    private final List<FeatureSample> samples = new ArrayList<>();
    private final AtomicInteger interruptions = new AtomicInteger();
    private final AtomicBoolean uploading = new AtomicBoolean();
    private volatile boolean paused;
    private volatile boolean closed;
    private long stoppedAt;
    private int droppedEvents;

    public RecordingSession(
            final String sessionId, final UUID player, final String playerName, final Label label) {
        this(sessionId, player, playerName, label, 1, false);
    }

    public RecordingSession(final String sessionId, final UUID player, final String playerName, final Label label,
                            final int featureVersion, final boolean localReplay) {
        this.sessionId = sessionId;
        this.player = player;
        this.playerName = playerName;
        this.label = label;
        CloudContract.featureDimensions(featureVersion);
        this.featureVersion = featureVersion;
        this.events = localReplay ? new ArrayList<>() : null;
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
        recordEvent("attack", segment, now, sequence, 0, 0, targetGeometry, null);
    }

    public void recordRotation(final String segment, final long now, final long sequence, final float yaw, final float pitch) {
        recordRotation(segment, now, sequence, yaw, pitch, null);
    }

    public synchronized void recordRotation(final String segment, final long now, final long sequence,
                                            final float yaw, final float pitch, final Long clientTick) {
        if (Float.isFinite(yaw) && Float.isFinite(pitch)) {
            recordEvent("rotation", segment, now, sequence, yaw, pitch, null, clientTick);
        }
    }

    public synchronized void recordWindowReady(final String segment, final long now, final long sequence) {
        recordEvent("window_ready", segment, now, sequence, 0, 0, null, null);
    }

    private void recordEvent(final String kind, final String segment, final long now, final long sequence,
                             final float yaw, final float pitch, final AttackTargetGeometry targetGeometry,
                             final Long clientTick) {
        if (events == null || paused || closed) {
            return;
        }
        if (events.size() >= MAX_REPLAY_EVENTS) {
            droppedEvents++;
            return;
        }
        events.add(new ReplayEvent(kind, segment, Math.max(0L, now - startedAt), sequence, yaw, pitch,
                targetGeometry, clientTick));
    }

    synchronized Replay replay() {
        if (events == null || !closed) {
            throw new IllegalStateException("Stop the replay recording before saving it");
        }
        final String key = UUID.nameUUIDFromBytes(("watchneko-replay:" + player)
                .getBytes(StandardCharsets.UTF_8)).toString();
        return new Replay(sessionId, key, label, stoppedAt - startedAt, droppedEvents, true, List.copyOf(events));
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
            stoppedAt = System.nanoTime();
            closed = true;
        }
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
