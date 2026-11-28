package cc.watchneko.cloud;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** Batches samples from the same gateway and keeps each player's responses in submission order. */
final class InferenceBatcher implements AutoCloseable {
    private static final int MAX_IN_FLIGHT = 2;
    static final int DEFAULT_WAIT_MS = 100;
    private static final long GATHER_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private record Pending(String player, FeatureSample sample, long queuedAt,
                           CompletableFuture<CloudGateway.Answer> result) {}

    private final Map<String, Deque<Pending>> waiting = new LinkedHashMap<>();
    private final Set<String> busyPlayers = new HashSet<>();
    private final Set<List<Pending>> inFlight = new HashSet<>();
    private final ExecutorService workers;
    private final ScheduledThreadPoolExecutor timer;
    private final Function<List<FeatureSample>, InferenceResult> infer;
    private final long timeoutNanos;
    private final long flushDelayNanos;
    private final int batchSize;
    private final int maximumBatchSize;
    private int waitingCount;
    private boolean closed;
    private ScheduledFuture<?> nextFlush;
    private long scheduleGeneration;
    private long scheduledFor;
    private CloudContractException quotaAdvice;
    private long quotaResumeAt;
    private int nextQuotaBatchLimit;
    private List<Pending> quotaProbe;
    private String lastQuotaPlayer;

    InferenceBatcher(int batchSize, int timeoutMillis, Function<List<FeatureSample>, InferenceResult> infer,
                     ThreadFactory threads) {
        this(batchSize, batchSize, timeoutMillis, infer, threads);
    }

    InferenceBatcher(int batchSize, int maximumBatchSize, int timeoutMillis,
                     Function<List<FeatureSample>, InferenceResult> infer, ThreadFactory threads) {
        this(batchSize, maximumBatchSize, timeoutMillis, DEFAULT_WAIT_MS, infer, threads);
    }

    InferenceBatcher(int batchSize, int maximumBatchSize, int timeoutMillis, int batchWaitMillis,
                     Function<List<FeatureSample>, InferenceResult> infer, ThreadFactory threads) {
        this.batchSize = batchSize;
        this.maximumBatchSize = Math.max(batchSize, maximumBatchSize);
        this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        this.flushDelayNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(batchWaitMillis), timeoutNanos / 2);
        this.infer = infer;
        workers = new ThreadPoolExecutor(MAX_IN_FLIGHT, MAX_IN_FLIGHT, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(MAX_IN_FLIGHT), threads);
        timer = new ScheduledThreadPoolExecutor(1, threads);
        timer.setRemoveOnCancelPolicy(true);
    }

    synchronized CompletableFuture<CloudGateway.Answer> submit(String player, FeatureSample sample) {
        final Deque<Pending> playerQueue = waiting.get(player);
        final long now = System.nanoTime();
        final long quotaWait = quotaWait(now);
        final boolean playerQueueFull = playerQueue != null && playerQueue.size() >= 2L * batchSize;
        final boolean replaceOldest = playerQueueFull && quotaWait > 0 && quotaWait < timeoutNanos;
        if (closed || (!replaceOldest && (waitingCount >= 128L * batchSize || playerQueueFull))) {
            return CompletableFuture.failedFuture(new RejectedExecutionException("Inference queue is full or closed"));
        }
        if (quotaWait >= timeoutNanos) {
            return CompletableFuture.failedFuture(quotaAdvice);
        }

        // Under quota pressure, the newer sample leaves more time for the response after resumption.
        final Pending displaced = replaceOldest ? playerQueue.removeFirst() : null;
        final CompletableFuture<CloudGateway.Answer> result = new CompletableFuture<>();
        waiting.computeIfAbsent(player, ignored -> new ArrayDeque<>())
                .addLast(new Pending(player, sample, now, result));
        if (displaced == null) {
            waitingCount++;
        }
        if (quotaWait > 0) {
            schedule(quotaWait);
        } else if (nextFlush == null || (!busyPlayers.contains(player) && inFlight.size() < MAX_IN_FLIGHT)) {
            final int limit = batchLimit();
            if (quotaProbe != null) {
                schedule(timeoutNanos);
            } else if (waitingCount >= limit) {
                schedule(nextQuotaBatchLimit > 0 ? Math.min(GATHER_NANOS, flushDelayNanos) : 0);
            } else if (waitingCount >= Math.min(batchSize, limit)) {
                schedule(Math.min(GATHER_NANOS, flushDelayNanos));
            } else {
                schedule(flushDelayNanos);
            }
        }
        if (displaced != null) {
            displaced.result().completeExceptionally(
                    new RejectedExecutionException("Inference sample replaced during quota pause"));
        }
        return result;
    }

    /** Queued work for a disconnected or reloaded player can release capacity immediately. */
    synchronized void discard(String player) {
        final Deque<Pending> removed = waiting.remove(player);
        if (removed != null) {
            waitingCount -= removed.size();
            removed.forEach(pending -> pending.result().cancel(false));
        }
        for (List<Pending> batch : inFlight) {
            batch.stream().filter(pending -> pending.player().equals(player))
                    .forEach(pending -> pending.result().cancel(false));
        }
    }

    private void schedule(long delayNanos) {
        final long due = System.nanoTime() + Math.max(0L, delayNanos);
        if (nextFlush != null) {
            if (scheduledFor - due <= 0) {
                return;
            }
            nextFlush.cancel(false);
        }
        scheduledFor = due;
        final long generation = ++scheduleGeneration;
        nextFlush = timer.schedule(() -> flush(generation), Math.max(0L, delayNanos), TimeUnit.NANOSECONDS);
    }

    private synchronized void flush(long generation) {
        if (closed || generation != scheduleGeneration) {
            return;
        }
        nextFlush = null;
        final long now = System.nanoTime();
        expire(now);
        final long quotaWait = quotaWait(now);
        while (quotaWait == 0 && quotaProbe == null && waitingCount > 0 && inFlight.size() < MAX_IN_FLIGHT) {
            int eligible = 0;
            long age = 0;
            for (var entry : waiting.entrySet()) {
                if (!busyPlayers.contains(entry.getKey())) {
                    eligible += entry.getValue().size();
                    age = Math.max(age, now - entry.getValue().getFirst().queuedAt());
                }
            }
            if (eligible == 0) {
                break;
            }
            final int limit = batchLimit();
            if (eligible < Math.min(batchSize, limit) && age < flushDelayNanos) {
                schedule(flushDelayNanos - age);
                return;
            }

            final List<Pending> batch = takeBatch(limit);
            if (nextQuotaBatchLimit > 0) {
                // The capacity hint applies to one request.
                quotaProbe = batch;
                nextQuotaBatchLimit = 0;
            }
            inFlight.add(batch);
            batch.forEach(pending -> busyPlayers.add(pending.player()));
            workers.execute(() -> send(batch));
        }
        if (waitingCount > 0) {
            long remaining = timeoutNanos;
            for (Deque<Pending> queue : waiting.values()) {
                remaining = Math.min(remaining, timeoutNanos - (now - queue.getFirst().queuedAt()));
            }
            schedule(quotaWait > 0 ? Math.min(remaining, quotaWait) : remaining);
        }
    }

    private int batchLimit() {
        return nextQuotaBatchLimit > 0 ? Math.min(maximumBatchSize, nextQuotaBatchLimit) : maximumBatchSize;
    }

    private long quotaWait(long now) {
        return quotaAdvice == null ? 0 : Math.max(0, quotaResumeAt - now);
    }

    private synchronized void observeQuota(CloudContractException error) {
        final long resume = System.nanoTime() + TimeUnit.SECONDS.toNanos(error.retryAfterSeconds());
        if (!closed && (quotaAdvice == null || resume - quotaResumeAt >= 0)) {
            quotaAdvice = error;
            quotaResumeAt = resume;
            nextQuotaBatchLimit = error.nextBatchLimit();
        }
    }

    private void expire(long now) {
        final var queues = waiting.values().iterator();
        while (queues.hasNext()) {
            final Deque<Pending> queue = queues.next();
            while (!queue.isEmpty() && now - queue.getFirst().queuedAt() >= timeoutNanos) {
                final Pending expired = queue.removeFirst();
                waitingCount--;
                expired.result().completeExceptionally(new TimeoutException("Inference sample expired in queue"));
            }
            if (queue.isEmpty()) {
                queues.remove();
            }
        }
    }

    private List<Pending> takeBatch(int limit) {
        final List<Pending> batch = new ArrayList<>(Math.min(limit, waitingCount));
        final Deque<String> players = waitingOrder();
        while (!players.isEmpty() && batch.size() < limit) {
            final String player = players.removeFirst();
            if (busyPlayers.contains(player)) {
                continue;
            }
            final Deque<Pending> queue = waiting.remove(player);
            batch.add(queue.removeFirst());
            waitingCount--;
            if (!queue.isEmpty()) {
                waiting.put(player, queue);
                players.addLast(player);
            }
        }
        return batch;
    }

    private Deque<String> waitingOrder() {
        if (nextQuotaBatchLimit == 0) {
            return new ArrayDeque<>(waiting.keySet());
        }
        final List<String> players = new ArrayList<>(waiting.keySet());
        players.sort(String::compareTo);
        if (lastQuotaPlayer != null) {
            final int cursor = Collections.binarySearch(players, lastQuotaPlayer);
            final int first = cursor >= 0 ? cursor + 1 : -cursor - 1;
            Collections.rotate(players, -first);
        }
        return new ArrayDeque<>(players);
    }

    private void send(List<Pending> batch) {
        String lastAcceptedPlayer = null;
        try {
            final List<Pending> pending = batch.stream()
                    .filter(sample -> !sample.result().isDone()
                            && System.nanoTime() - sample.queuedAt() < timeoutNanos)
                    .toList();
            if (!pending.isEmpty()) {
                final InferenceResult result = infer.apply(pending.stream().map(Pending::sample).toList());
                final Map<String, Verdict> verdicts = match(pending, result);
                lastAcceptedPlayer = pending.get(pending.size() - 1).player();
                for (Pending sample : pending) {
                    if (System.nanoTime() - sample.queuedAt() < timeoutNanos) {
                        sample.result().complete(new CloudGateway.Answer(result.modelId(), result.deploymentGeneration(),
                                sample.queuedAt() + timeoutNanos,
                                verdicts.get(sample.sample().sampleId())));
                    }
                }
            }
            for (Pending sample : batch) {
                if (!sample.result().isDone()) {
                    sample.result().completeExceptionally(new TimeoutException("Inference missed its deadline"));
                }
            }
        } catch (RuntimeException error) {
            if (error instanceof CloudContractException contract && contract.hasQuotaAdvice()) {
                observeQuota(contract);
            }
            batch.forEach(pending -> pending.result().completeExceptionally(error));
        } finally {
            synchronized (this) {
                inFlight.remove(batch);
                if (quotaProbe == batch) {
                    quotaProbe = null;
                    if (lastAcceptedPlayer != null) {
                        lastQuotaPlayer = lastAcceptedPlayer;
                    }
                }
                batch.forEach(pending -> busyPlayers.remove(pending.player()));
                if (!closed && waitingCount > 0) {
                    schedule(0);
                }
            }
        }
    }

    private static Map<String, Verdict> match(List<Pending> pending, InferenceResult result) {
        if (result.modelId() == null || result.modelId().isBlank()
                || result.verdicts() == null || result.verdicts().size() != pending.size()) {
            throw new IllegalArgumentException("Incomplete inference response");
        }
        final Set<String> expected = new HashSet<>();
        pending.forEach(sample -> expected.add(sample.sample().sampleId()));
        final Map<String, Verdict> verdicts = new HashMap<>();
        for (Verdict verdict : result.verdicts()) {
            if (verdict == null || !expected.remove(verdict.sampleId()) || verdict.verdict() == null
                    || !Double.isFinite(verdict.score()) || verdict.score() < 0 || verdict.score() > 1) {
                throw new IllegalArgumentException("Unexpected inference verdict");
            }
            verdicts.put(verdict.sampleId(), verdict);
        }
        return verdicts;
    }

    @Override
    public synchronized void close() {
        closed = true;
        timer.shutdownNow();
        workers.shutdownNow();
        waiting.values().forEach(queue -> queue.forEach(pending -> pending.result().cancel(false)));
        inFlight.forEach(batch -> batch.forEach(pending -> pending.result().cancel(false)));
        waiting.clear();
        waitingCount = 0;
    }
}
