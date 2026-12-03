package cc.watchneko.cloud;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.utils.anticheat.LogUtil;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/** One installation's cloud credentials, model discovery and bounded request queues. */
public final class CloudGateway {
    static final long RECOVERY_INTERVAL_SECONDS = 30L;

    public record Answer(String modelId, long generation, long deadline, Verdict verdict) {}

    private static volatile CloudGateway current;
    private static ConfigManager lastConfig;
    private static ScheduledExecutorService recovery;
    private static long configGeneration;
    private static boolean reloading;

    private final CloudClient client;
    private final CloudSettings settings;
    private final InferenceBatcher inference;
    private final ThreadPoolExecutor uploads = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8), daemonThreads("watchneko-upload"));
    private final Set<CompletableFuture<SampleUploadResult>> pendingUploads = ConcurrentHashMap.newKeySet();
    private final LongAdder submitted = new LongAdder();
    private final LongAdder classified = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private final LongAdder shadowAlerts = new LongAdder();
    private volatile ModelMetadata metadata;

    private CloudGateway(final CloudClient client, final CloudSettings settings, final ModelMetadata metadata,
                         final int batchSize, final int maximumBatchSize, final int timeoutMillis,
                         final int batchWaitMillis) {
        this.client = client;
        this.settings = settings;
        this.metadata = metadata;
        inference = new InferenceBatcher(batchSize, maximumBatchSize, timeoutMillis, batchWaitMillis, client::infer,
                daemonThreads("watchneko-inference"));
    }

    public static CloudGateway current() {
        return current;
    }

    public boolean canInfer() {
        return metadata != null;
    }

    public int featureVersion() {
        return settings.version();
    }

    public boolean shadow() {
        return settings.shadow();
    }

    public long deploymentGeneration() {
        final ModelMetadata current = metadata;
        return current == null ? 0 : current.deploymentGeneration();
    }

    public static void reload(final ConfigManager config) {
        final long generation;
        final CloudGateway detached;
        synchronized (CloudGateway.class) {
            generation = ++configGeneration;
            lastConfig = config;
            reloading = true;
            detached = replace(null);
        }
        // Closing waits on in-flight inference, so it happens outside the class lock.
        dispose(detached);
        final CloudGateway gateway = attemptFrom(config);
        final CloudGateway previous;
        final boolean stale;
        synchronized (CloudGateway.class) {
            stale = generation != configGeneration;
            previous = stale ? null : replace(gateway);
            if (!stale) {
                reloading = false;
                if (recovery == null && config.getBooleanElse("AnalysisA.cloud.enabled", false)) {
                    recovery = Executors.newSingleThreadScheduledExecutor(daemonThreads("watchneko-cloud-recovery"));
                    recovery.scheduleWithFixedDelay(CloudGateway::recoverIfNeeded, RECOVERY_INTERVAL_SECONDS,
                            RECOVERY_INTERVAL_SECONDS, TimeUnit.SECONDS);
                }
            }
        }
        dispose(previous);
        if (stale) {
            dispose(gateway);
        }
    }

    public static Optional<CloudGateway> attempt(final CloudTransport transport, final CloudSettings settings) {
        return attempt(transport, settings, 8, 8, 2000, InferenceBatcher.DEFAULT_WAIT_MS);
    }

    private static Optional<CloudGateway> attempt(
            final CloudTransport transport, final CloudSettings settings, final int batchSize,
            final int maximumBatchSize, final int timeout, final int batchWaitMillis) {
        try {
            final CloudClient client = new CloudClient(transport, settings);
            return Optional.of(new CloudGateway(client, settings, compatibleModel(client, settings.version()),
                    batchSize, maximumBatchSize, timeout, batchWaitMillis));
        } catch (RuntimeException exception) {
            log(() -> LogUtil.error("AnalysisA could not reach the cloud", exception));
            return Optional.empty();
        }
    }

    private static ModelMetadata compatibleModel(final CloudClient client, final int version) {
        final ModelMetadata found = client.fetchModelMetadata().orElse(null);
        if (found != null && found.featureDimensions() != CloudContract.featureDimensions(version)) {
            log(() -> LogUtil.warn("AnalysisA cannot use cloud feature width " + found.featureDimensions()));
            return null;
        }
        return found;
    }

    static void recoverIfNeeded() {
        final ConfigManager config;
        final long generation;
        final CloudGateway existing;
        synchronized (CloudGateway.class) {
            config = lastConfig;
            if (reloading || config == null || !config.getBooleanElse("AnalysisA.cloud.enabled", false)) {
                return;
            }
            generation = configGeneration;
            existing = current;
        }
        if (existing != null) {
            try {
                existing.metadata = compatibleModel(existing.client, existing.featureVersion());
            } catch (RuntimeException exception) {
                existing.metadata = null;
                log(() -> LogUtil.error("AnalysisA could not refresh the cloud model", exception));
            }
            if (existing.shadow() && existing.submitted.sum() > 0) {
                log(() -> LogUtil.info("AnalysisA shadow totals: submitted=" + existing.submitted.sum()
                        + ", classified=" + existing.classified.sum() + ", dropped=" + existing.dropped.sum()
                        + ", alerts=" + existing.shadowAlerts.sum()));
            }
            return;
        }
        final CloudGateway gateway = attemptFrom(config);
        final CloudGateway previous;
        final boolean published;
        synchronized (CloudGateway.class) {
            published = generation == configGeneration && current == null;
            previous = published ? replace(gateway) : null;
        }
        dispose(previous);
        if (!published) {
            dispose(gateway);
        }
    }

    private static CloudGateway attemptFrom(final ConfigManager config) {
        if (!config.getBooleanElse("AnalysisA.cloud.enabled", false)) {
            return null;
        }
        final String endpoint = config.getStringElse("AnalysisA.cloud.endpoint", "");
        final String apiKey = config.getStringElse("AnalysisA.cloud.api-key", "");
        final String serverId = config.getStringElse("AnalysisA.cloud.server-id", "");
        if (endpoint.isBlank() || apiKey.isBlank() || serverId.isBlank()) {
            log(() -> LogUtil.warn("AnalysisA cloud is enabled but endpoint, api-key or server-id is missing"));
            return null;
        }

        final int timeout = Math.max(1, config.getIntElse("AnalysisA.cloud.timeout-ms", 2000));
        final int version = config.getIntElse("AnalysisA.cloud.protocol-version", 1);
        final int batchSize = Math.max(1, config.getIntElse("AnalysisA.batch-size", 8));
        final int maximumBatchSize = config.getIntElse("AnalysisA.max-batch-size", batchSize);
        final int batchWaitMillis = Math.max(0, config.getIntElse("AnalysisA.batch-wait-ms", InferenceBatcher.DEFAULT_WAIT_MS));
        try {
            final boolean shadow = switch (config.getStringElse("AnalysisA.cloud.mode", "auto")
                    .trim().toLowerCase(Locale.ROOT)) {
                case "auto" -> version == 2;
                case "shadow" -> true;
                case "active" -> false;
                default -> throw new IllegalArgumentException("AnalysisA.cloud.mode must be auto, shadow or active");
            };
            return attempt(new HttpCloudTransport(endpoint, Duration.ofMillis(timeout)),
                    new CloudSettings(apiKey, serverId, version, shadow), batchSize, maximumBatchSize, timeout,
                    batchWaitMillis)
                    .orElse(null);
        } catch (IllegalArgumentException exception) {
            log(() -> LogUtil.error("AnalysisA cloud settings are invalid", exception));
            return null;
        }
    }

    public CompletableFuture<Answer> submit(final String player, final FeatureSample sample) {
        submitted.increment();
        return inference.submit(player, sample).whenComplete((answer, error) -> {
            if (error == null) {
                classified.increment();
            } else {
                dropped.increment();
            }
        });
    }

    public void recordShadowAlert() {
        shadowAlerts.increment();
    }

    public void discard(final String player) {
        inference.discard(player);
    }

    public CompletableFuture<SampleUploadResult> uploadAsync(
            final String sessionId, final Label label, final List<FeatureSample> samples) {
        return uploadAsync(sessionId, label, samples, featureVersion());
    }

    public CompletableFuture<SampleUploadResult> uploadAsync(
            final String sessionId, final Label label, final List<FeatureSample> samples, final int version) {
        final CompletableFuture<SampleUploadResult> result = new CompletableFuture<>();
        pendingUploads.add(result);
        result.whenComplete((value, error) -> pendingUploads.remove(result));
        try {
            uploads.execute(() -> {
                if (result.isDone()) {
                    return;
                }
                try {
                    result.complete(client.uploadSamples(sessionId, label, samples, version));
                } catch (RuntimeException error) {
                    result.completeExceptionally(error);
                }
            });
        } catch (RejectedExecutionException error) {
            result.completeExceptionally(error);
        }
        return result;
    }

    /** Publishes {@code next} and hands back the gateway it replaced; the caller closes it outside the lock. */
    private static CloudGateway replace(final CloudGateway next) {
        final CloudGateway previous = current;
        current = next;
        return previous;
    }

    private static void dispose(final CloudGateway gateway) {
        if (gateway != null) gateway.close();
    }

    public static void shutdown() {
        final CloudGateway previous;
        final ScheduledExecutorService timer;
        synchronized (CloudGateway.class) {
            configGeneration++;
            lastConfig = null;
            reloading = false;
            previous = replace(null);
            timer = recovery;
            recovery = null;
        }
        dispose(previous);
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    private void close() {
        inference.close();
        pendingUploads.forEach(result -> result.cancel(false));
        uploads.shutdownNow();
    }

    private static void log(final Runnable action) {
        try {
            action.run();
        } catch (Throwable ignored) {
            // Logging must never be what breaks detection. The plugin logger resolves through the running
            // plugin instance, which is absent in headless contexts and not ready during the earliest
            // startup; there it fails with an Error rather than an Exception.
        }
    }

    private static ThreadFactory daemonThreads(final String name) {
        return runnable -> {
            final Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }
}
