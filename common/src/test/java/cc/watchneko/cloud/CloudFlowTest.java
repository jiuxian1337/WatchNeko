package cc.watchneko.cloud;

import cc.watchneko.analysis.AttackTargetGeometry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudFlowTest {
    @Test
    void putsTwoPlayersInOneBatchAndMatchesBySampleId() throws Exception {
        final AtomicReference<List<FeatureSample>> sent = new AtomicReference<>();
        try (var batcher = new InferenceBatcher(2, 2000, samples -> {
            sent.set(samples);
            return new InferenceResult(1, "model", List.of(
                    new Verdict("two", 0.0, VerdictLabel.LEGIT_LIKE),
                    new Verdict("one", 1.0, VerdictLabel.CHEAT_LIKE)));
        }, Thread::new)) {
            java.util.concurrent.CompletableFuture<CloudGateway.Answer> first, second;
            synchronized (batcher) {
                first = batcher.submit("first", sample("one"));
                second = batcher.submit("second", sample("two"));
            }
            assertEquals(VerdictLabel.CHEAT_LIKE, first.get(2, TimeUnit.SECONDS).verdict().verdict());
            assertEquals(VerdictLabel.LEGIT_LIKE, second.get(2, TimeUnit.SECONDS).verdict().verdict());
            assertEquals(2, sent.get().size());
        }
    }

    @Test
    void flushesTailAndRejectsAnUnrelatedResponse() {
        try (var batcher = new InferenceBatcher(8, 2000, samples ->
                new InferenceResult(1, "model", List.of(new Verdict("unknown", 1.0, VerdictLabel.CHEAT_LIKE))),
                Thread::new)) {
            final var result = batcher.submit("first", sample("one"));
            final var error = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof IllegalArgumentException);
        }
    }

    @Test
    void sendsAnAvailableBurstLargerThanTheDispatchThreshold() throws Exception {
        final var dispatched = new AtomicReference<List<FeatureSample>>();
        try (var batcher = new InferenceBatcher(2, 4, 2000, samples -> {
            dispatched.set(samples);
            return new InferenceResult(1, "model", samples.stream()
                    .map(sample -> new Verdict(sample.sampleId(), 0, VerdictLabel.LEGIT_LIKE)).toList());
        }, Thread::new)) {
            final java.util.concurrent.CompletableFuture<CloudGateway.Answer> first, second, third;
            synchronized (batcher) {
                first = batcher.submit("first", sample("one"));
                second = batcher.submit("second", sample("two"));
                third = batcher.submit("third", sample("three"));
            }
            java.util.concurrent.CompletableFuture.allOf(first, second, third).get(2, TimeUnit.SECONDS);
            assertEquals(List.of("one", "two", "three"), dispatched.get().stream().map(FeatureSample::sampleId).toList());
        }
    }

    @Test
    void sendsAnIdlePlayersTailWhileAnotherPlayerHasARequestInFlight() throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (var batcher = new InferenceBatcher(8, 8, 10_000, 20, samples -> {
            if (samples.get(0).sampleId().equals("first")) {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
            }
            return new InferenceResult(1, "model", samples.stream()
                    .map(sample -> new Verdict(sample.sampleId(), 0, VerdictLabel.LEGIT_LIKE)).toList());
        }, Thread::new)) {
            final var first = batcher.submit("busy", sample("first"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            final var buffered = batcher.submit("busy", sample("buffered"));
            try {
                // Let the timer switch to waiting for the busy player's expiry.
                Thread.sleep(120);
                final var other = batcher.submit("other", sample("other"));
                assertEquals("other", other.get(2, TimeUnit.SECONDS).verdict().sampleId());
                assertFalse(first.isDone());
                assertFalse(buffered.isDone());
            } finally {
                release.countDown();
            }
            assertEquals("buffered", buffered.get(2, TimeUnit.SECONDS).verdict().sampleId());
        }
    }

    @Test
    void shrinksTheNextBatchWhenTheCloudReportsPartialCapacity() throws Exception {
        final List<Integer> sent = Collections.synchronizedList(new ArrayList<>());
        try (var batcher = new InferenceBatcher(4, 8, 2000, 10, samples -> {
            sent.add(samples.size());
            if (sent.size() == 1) {
                throw new CloudContractException(429, "two samples fit", 0, 2);
            }
            return new InferenceResult(1, "model", samples.stream()
                    .map(sample -> new Verdict(sample.sampleId(), 0, VerdictLabel.LEGIT_LIKE)).toList());
        }, Thread::new)) {
            CompletableFuture<CloudGateway.Answer> rejected;
            synchronized (batcher) {
                rejected = batcher.submit("one", sample("old-1"));
                batcher.submit("two", sample("old-2"));
                batcher.submit("three", sample("old-3"));
                batcher.submit("four", sample("old-4"));
            }
            assertThrows(ExecutionException.class, () -> rejected.get(2, TimeUnit.SECONDS));
            CompletableFuture<CloudGateway.Answer> one, two, three;
            synchronized (batcher) {
                one = batcher.submit("one", sample("new-1"));
                two = batcher.submit("two", sample("new-2"));
                three = batcher.submit("three", sample("new-3"));
            }
            CompletableFuture.allOf(one, two, three).get(2, TimeUnit.SECONDS);
            assertEquals(List.of(4, 2, 1), sent);
        }
    }

    @Test
    void sharesTheQuotaPauseWithOtherPlayersWhenNoWindowCanSurviveIt() throws Exception {
        final var requests = new AtomicInteger();
        try (var batcher = new InferenceBatcher(1, 1, 1000, 0, samples -> {
            requests.incrementAndGet();
            throw new CloudContractException(429, "quota exhausted", 3, 1);
        }, Thread::new)) {
            final var first = batcher.submit("first", sample("first"));
            assertThrows(ExecutionException.class, () -> first.get(2, TimeUnit.SECONDS));
            final var other = batcher.submit("other", sample("other"));
            final var error = assertThrows(ExecutionException.class, () -> other.get(2, TimeUnit.SECONDS));
            assertTrue(((CloudContractException) error.getCause()).hasQuotaAdvice());
            assertEquals(1, requests.get());
        }
    }

    @Test
    void sendsAQueuedWindowAfterTheQuotaPauseWhenItsDeadlineStillAllowsIt() throws Exception {
        final var requests = new AtomicInteger();
        try (var batcher = new InferenceBatcher(1, 1, 2500, 0, samples -> {
            if (requests.incrementAndGet() == 1) {
                throw new CloudContractException(429, "quota exhausted", 1, 1);
            }
            return new InferenceResult(1, "model",
                    List.of(new Verdict(samples.get(0).sampleId(), 0, VerdictLabel.LEGIT_LIKE)));
        }, Thread::new)) {
            final var first = batcher.submit("first", sample("first"));
            assertThrows(ExecutionException.class, () -> first.get(2, TimeUnit.SECONDS));
            final var second = batcher.submit("second", sample("second"));
            assertThrows(java.util.concurrent.TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
            assertEquals(1, requests.get());
            assertEquals("second", second.get(2, TimeUnit.SECONDS).verdict().sampleId());
            assertEquals(2, requests.get());
        }
    }

    @Test
    void replacesTheOldestWindowInAFullPlayerQueueDuringQuotaPause() throws Exception {
        final List<String> sent = Collections.synchronizedList(new ArrayList<>());
        try (var batcher = new InferenceBatcher(1, 1, 4000, 0, samples -> {
            final String id = samples.get(0).sampleId();
            sent.add(id);
            if (id.equals("notice")) {
                throw new CloudContractException(429, "quota exhausted", 1, 1);
            }
            return new InferenceResult(1, "model", List.of(new Verdict(id, 0, VerdictLabel.LEGIT_LIKE)));
        }, Thread::new)) {
            final var notice = batcher.submit("guide", sample("notice"));
            assertThrows(ExecutionException.class, () -> notice.get(2, TimeUnit.SECONDS));
            final CompletableFuture<CloudGateway.Answer> oldest, first, second;
            synchronized (batcher) {
                oldest = batcher.submit("player", sample("oldest"));
                first = batcher.submit("player", sample("first"));
                second = batcher.submit("player", sample("second"));
            }
            final var error = assertThrows(ExecutionException.class, () -> oldest.get(1, TimeUnit.SECONDS));
            assertInstanceOf(RejectedExecutionException.class, error.getCause());
            CompletableFuture.allOf(first, second).get(3, TimeUnit.SECONDS);
            assertEquals(List.of("notice", "first", "second"), sent);
        }
    }

    @Test
    void rotatesTheStartOfSuccessiveQuotaLimitedBatches() throws Exception {
        final List<List<String>> limited = Collections.synchronizedList(new ArrayList<>());
        try (var batcher = new InferenceBatcher(4, 8, 2000, 10, samples -> {
            if (samples.get(0).sampleId().startsWith("notice")) {
                throw new CloudContractException(429, "two samples fit", 0, 2);
            }
            if (samples.size() == 2) {
                limited.add(samples.stream().map(FeatureSample::sampleId).toList());
            }
            return new InferenceResult(1, "model", samples.stream()
                    .map(sample -> new Verdict(sample.sampleId(), 0, VerdictLabel.LEGIT_LIKE)).toList());
        }, Thread::new)) {
            for (int turn = 1; turn <= 2; turn++) {
                final var notice = batcher.submit("guide", sample("notice-" + turn));
                assertThrows(ExecutionException.class, () -> notice.get(2, TimeUnit.SECONDS));
                final List<CompletableFuture<CloudGateway.Answer>> results = new ArrayList<>();
                synchronized (batcher) {
                    for (String player : List.of("a", "b", "c")) {
                        results.add(batcher.submit(player, sample(turn + "-" + player)));
                    }
                }
                CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).get(2, TimeUnit.SECONDS);
            }
            assertEquals(List.of(List.of("1-a", "1-b"), List.of("2-c", "2-a")), limited);
        }
    }

    @Test
    void readsQuotaAdviceFromTheSharedContractFixture() throws Exception {
        Path fixture = Path.of("contract/fixtures/quota/oversized_batch.json");
        if (!Files.isRegularFile(fixture)) {
            fixture = Path.of("..").resolve(fixture);
        }
        final var document = CloudJson.parse(Files.readString(fixture));
        final var request = document.getAsJsonObject("request");
        final var response = document.getAsJsonObject("response");
        final var headers = response.getAsJsonObject("headers");
        final List<FeatureSample> samples = new ArrayList<>();
        for (var entry : request.getAsJsonObject("body").getAsJsonArray("samples")) {
            samples.add(CloudJson.read(entry.toString(), FeatureSample.class));
        }
        final var client = new CloudClient(sent -> {
            assertEquals(request.get("method").getAsString(), sent.method());
            assertEquals(request.get("path").getAsString(), sent.path());
            assertEquals(request.getAsJsonObject("body"), CloudJson.parse(sent.body()));
            return new CloudResponse(response.get("status").getAsInt(), response.get("body").toString(),
                    headers.get(CloudContract.HEADER_RETRY_AFTER).getAsString(),
                    headers.get(CloudContract.HEADER_BATCH_LIMIT).getAsString());
        }, new CloudSettings("key-survival", "survival-1"));

        final var error = assertThrows(CloudContractException.class, () -> client.infer(samples));
        assertEquals(response.get("status").getAsInt(), error.status());
        assertTrue(error.hasQuotaAdvice());
        assertEquals(0, error.retryAfterSeconds());
        assertEquals(document.get("samples_per_minute").getAsInt(), error.nextBatchLimit());
    }

    @Test
    void recordingIdsSurvivePauseAndResume() {
        final RecordingSession session = new RecordingSession("session", UUID.randomUUID(), "Player", Label.LEGIT);
        assertTrue(session.addSample(new double[22]));
        session.pause();
        assertFalse(session.addSample(new double[22]));
        session.resume();
        assertTrue(session.addSample(new double[22]));
        session.close();
        assertFalse(session.addSample(new double[22]));
        assertEquals(List.of("Player-session-1", "Player-session-2"),
                session.samples().stream().map(FeatureSample::sampleId).toList());
    }

    @Test
    void explicitlySavesLocalReplayWithOrderedEvents(@TempDir Path directory) throws Exception {
        final var session = new RecordingSession("rs-" + UUID.randomUUID(), UUID.randomUUID(),
                "Player", Label.LEGIT, 1, true);
        final long now = System.nanoTime();
        for (int sequence = 1; sequence <= 11; sequence++) {
            if (sequence == 1) {
                session.recordRotation("segment", now + sequence, sequence, -2, 3);
            } else {
                session.recordRotation("segment", now + sequence, sequence, -2, 3, 100L + sequence / 2);
            }
            if (sequence == 6) {
                final var axes = new AttackTargetGeometry.AngularAxes(
                        new AttackTargetGeometry.AngularAxis(-3.0, 0.0, 20.0),
                        new AttackTargetGeometry.AngularAxis(14.0, 2.0, 22.0));
                session.recordAttack("segment", now + sequence, sequence, new AttackTargetGeometry(0.85, 3.5, 0.1, axes));
            } else if (sequence == 7) {
                session.recordAttack("segment", now + sequence, sequence);
            }
        }
        session.recordWindowReady("segment", now + 11, 6);
        session.close();
        final var saved = CloudJson.parse(Files.readString(ReplayRecording.save(directory, session)));
        assertEquals("legit", saved.get("label").getAsString());
        assertTrue(saved.get("recorded_window_readiness").getAsBoolean());
        final var events = saved.getAsJsonArray("events");
        assertEquals(14, events.size());
        assertEquals(-2.0, events.get(0).getAsJsonObject().get("delta_yaw").getAsDouble());
        assertEquals(3.0, events.get(0).getAsJsonObject().get("delta_pitch").getAsDouble());
        assertEquals(1, session.readyWindowCount());
        final var geometry = events.get(6).getAsJsonObject().getAsJsonObject("target_geometry");
        assertEquals(0.85, geometry.get("look_dot").getAsDouble());
        assertEquals(3.5, geometry.get("distance").getAsDouble());
        assertEquals(0.1, geometry.get("position_radius").getAsDouble());
        final var axes = geometry.getAsJsonObject("axes");
        assertEquals(-3.0, axes.getAsJsonObject("yaw").get("error_degrees").getAsDouble());
        assertEquals(22.0, axes.getAsJsonObject("pitch").get("span_degrees").getAsDouble());
        assertEquals(2.0, axes.getAsJsonObject("pitch").get("margin_degrees").getAsDouble());
        assertFalse(events.get(0).getAsJsonObject().has("target_geometry"));
        assertFalse(events.get(0).getAsJsonObject().has("client_tick"));
        assertEquals(101, events.get(1).getAsJsonObject().get("client_tick").getAsLong());
        assertFalse(events.get(6).getAsJsonObject().has("client_tick"));
        assertFalse(events.get(8).getAsJsonObject().has("target_geometry"));
        final var ready = events.get(13).getAsJsonObject();
        assertEquals("window_ready", ready.get("kind").getAsString());
        assertEquals(6, ready.get("sequence").getAsLong());
        assertEquals(events.get(12).getAsJsonObject().get("elapsed_nanos"), ready.get("elapsed_nanos"));
        assertFalse(saved.has("player_name"));
    }

    @Test
    void savesCutoffsForAResetAndAFinalDisconnect(@TempDir Path directory) throws Exception {
        final var session = new RecordingSession("rs-" + UUID.randomUUID(), UUID.randomUUID(),
                "Player", Label.LEGIT, 2, true);
        final long now = System.nanoTime();
        session.recordRotation("first", now, 7, -2, 3);
        session.recordSegmentEnd("first", now + 10);
        session.recordWindowReady("first", now + 11, 7);
        session.recordRotation("second", now + 20, 1, 4, -5);
        session.pause();
        session.recordSegmentEnd("second", now + 30);
        session.close();

        final var saved = CloudJson.parse(Files.readString(ReplayRecording.save(directory, session)));
        final var events = saved.getAsJsonArray("events");
        final var ends = saved.getAsJsonObject("segment_ends");
        final long firstRotation = events.get(0).getAsJsonObject().get("elapsed_nanos").getAsLong();
        assertEquals(2, events.size());
        assertEquals(0, session.readyWindowCount());
        assertEquals(0, session.droppedEvents());
        assertEquals(firstRotation + 10, ends.get("first").getAsLong());
        assertEquals(firstRotation + 30, ends.get("second").getAsLong());
    }

    @Test
    void savesRawMovementAndDistinguishesAmbiguousDamage(@TempDir Path directory) throws Exception {
        final UUID target = UUID.randomUUID();
        final var context = new RecordingSession.AttackContext(9, RecordingSession.playerKey(target), "player",
                new RecordingSession.Point(1, 2, 3), null, null);
        final var metadata = new RecordingSession.Metadata("test-server", "test-match", "build", "client", "server");
        final var session = new RecordingSession("rs-" + UUID.randomUUID(), UUID.randomUUID(),
                "Player", Label.LEGIT, 2, true, metadata);
        final long now = System.nanoTime();
        session.recordMovement("connection", now, 20, 100L,
                new RecordingSession.Movement("POSITION", true, false, true, 4.0, 5.0, 6.0, null, null));
        session.recordAttack("connection", now + 1, 7, null, 20, context);
        session.recordDamage(now + 3, 20, 9, target, "PLAYER", "ENTITY_ATTACK", false, 2.0);
        session.recordMovement("connection", now + 2, 20, 100L,
                new RecordingSession.Movement("ROTATION", false, true, false, null, null, null, 90f, -15f));
        session.recordAttack("connection", now + 4, 8, null, 20, context);
        session.recordAttack("connection", now + 5, 8, null, 20, context);
        session.recordDamage(now + 6, 20, 9, target, "PLAYER", "ENTITY_ATTACK", true, 0.0);
        assertTrue(session.markLabel("unknown", "Label not verified"));
        session.close();

        final var saved = CloudJson.parse(Files.readString(ReplayRecording.save(directory, session)));
        assertEquals(2, saved.get("schema_version").getAsInt());
        assertEquals("test-match", saved.getAsJsonObject("metadata").get("match_id").getAsString());
        assertEquals("unknown", saved.getAsJsonArray("label_marks").get(0).getAsJsonObject().get("label").getAsString());
        final var events = saved.getAsJsonArray("events");
        final var movement = events.get(0).getAsJsonObject().getAsJsonObject("movement");
        assertEquals(4.0, movement.get("x").getAsDouble());
        assertFalse(movement.has("yaw"));
        assertEquals(90f, events.get(2).getAsJsonObject().getAsJsonObject("movement").get("yaw").getAsFloat());
        final var matched = events.get(3).getAsJsonObject().getAsJsonObject("damage");
        assertEquals(events.get(1).getAsJsonObject().get("event_id"), matched.get("attack_event_id"));
        final var ambiguous = events.get(6).getAsJsonObject().getAsJsonObject("damage");
        assertEquals("ambiguous", ambiguous.get("association").getAsString());
        assertTrue(ambiguous.get("cancelled").getAsBoolean());
        assertFalse(ambiguous.has("attack_event_id"));
    }

    private static FeatureSample sample(String id) {
        return new FeatureSample(id, "Player", new double[22]);
    }
}
