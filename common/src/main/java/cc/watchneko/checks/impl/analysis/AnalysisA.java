package cc.watchneko.checks.impl.analysis;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.analysis.AttackTargetGeometry;
import cc.watchneko.analysis.RotationWindow;
import cc.watchneko.analysis.VerdictVotes;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.RotationCheck;
import cc.watchneko.cloud.CloudContractException;
import cc.watchneko.cloud.CloudGateway;
import cc.watchneko.cloud.FeatureSample;
import cc.watchneko.cloud.RecordingSession;
import cc.watchneko.cloud.RecordingSessions;
import cc.watchneko.cloud.SampleIdentity;
import cc.watchneko.cloud.VerdictLabel;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.anticheat.update.AttackAnchor;
import cc.watchneko.utils.anticheat.update.AttackSignalListener;
import cc.watchneko.utils.anticheat.update.RotationUpdate;

import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@CheckData(name = "AnalysisA", configName = "AnalysisA", description = "cloud-assisted rotation detection", decay = 0.05)
public final class AnalysisA extends Check implements RotationCheck, AttackSignalListener {
    private record PendingAnchor(long sequence, long time, RecordingSession recording) {}

    private final RotationWindow window = new RotationWindow();
    private final ArrayDeque<PendingAnchor> pendingAnchors = new ArrayDeque<>();
    private final String connection = UUID.randomUUID().toString();
    private VerdictVotes votes;
    private CloudGateway gateway;
    private RecordingSession recording;
    private long generation;
    private long modelGeneration;
    private String modelId;
    private long lastAnchor = -1;
    private long quotaGateUntil;
    private long quotaCooldownNanos;
    private long maxAnchorAgeNanos;
    private double gateMinEnergy;
    private long mitigateDamageMs;
    private boolean debugLog;
    private volatile boolean disconnected;

    public AnalysisA(final PlayerData player) {
        super(player);
        player.rotationSequence.addListener(this);
    }

    @Override
    public void onReload(final ConfigManager config) {
        debugLog = config.getBooleanElse("AnalysisA.debug-log", false);
        gateMinEnergy = Math.max(0.0, config.getDoubleElse("AnalysisA.local-gate-min-energy", 1.25));
        quotaCooldownNanos = TimeUnit.MILLISECONDS.toNanos(
                Math.max(1L, config.getIntElse("AnalysisA.quota-cooldown-ms", 30_000)));
        maxAnchorAgeNanos = TimeUnit.MILLISECONDS.toNanos(
                Math.max(1L, config.getIntElse("AnalysisA.cloud.timeout-ms", 2000)));
        mitigateDamageMs = Math.max(0L, (long) config.getDoubleElse("AnalysisA.mitigate-damage-ms", 5000L));
        votes = new VerdictVotes(config.getIntElse("AnalysisA.analysis-window-size", 10),
                config.getIntElse("AnalysisA.min-cheat-votes", 8),
                TimeUnit.MILLISECONDS.toNanos(config.getIntElse("AnalysisA.max-vote-age-ms", 0)));

        // The base constructor calls this before the window is allocated.
        if (window != null) {
            reset();
        }
    }

    @Override
    public void onAttack(final AttackAnchor anchor) {
        if (!prepare()) {
            return;
        }
        final long now = System.nanoTime();
        final long sequence = anchor.rotationSequence();
        if (recording != null && recording.localReplay()) {
            recording.recordAttack(segment(), now, sequence, AttackTargetGeometry.capture(player, anchor.entityId()));
        }
        if (sequence == lastAnchor || recording == null && !gateway.canInfer()) {
            return;
        }
        lastAnchor = sequence;
        pendingAnchors.addLast(new PendingAnchor(sequence, now, recording));
        collect(now);
    }

    @Override
    public void process(final RotationUpdate update) {
        if (!prepare()) {
            return;
        }
        final long now = System.nanoTime();
        final long sequence = player.rotationSequence.position();
        if (recording != null && recording.localReplay()) {
            final long tick = player.movementSimulation.tick();
            final Long clientTick = player.movementSimulation.isUnified() && player.supportsEndTick() && tick > 0
                    ? tick : null;
            recording.recordRotation(segment(), now, sequence, update.getDeltaXRot(), update.getDeltaYRot(), clientTick);
        }
        window.append(sequence, now, update.getDeltaXRot(), update.getDeltaYRot());
        collect(now);
    }

    private boolean prepare() {
        if (disconnected) {
            return false;
        }
        final CloudGateway current = CloudGateway.current();
        final RecordingSession session = RecordingSessions.active(player.uuid)
                .filter(active -> !active.isClosed() && !active.isPaused()).orElse(null);
        if (current != gateway || session != recording) {
            reset();
            gateway = current;
            recording = session;
        }
        if (!shouldModifyPackets()) {
            if (window.size() != 0 || !pendingAnchors.isEmpty()) {
                reset();
            }
            return false;
        }
        return current != null || session != null;
    }

    private void collect(final long now) {
        while (!pendingAnchors.isEmpty()) {
            final PendingAnchor anchor = pendingAnchors.getFirst();
            final RotationWindow.State state = window.state(anchor.sequence());
            if (state == RotationWindow.State.WAITING_FOR_ROTATIONS && now - anchor.time() < maxAnchorAgeNanos) {
                return;
            }
            pendingAnchors.removeFirst();
            if (state != RotationWindow.State.READY || now - anchor.time() >= maxAnchorAgeNanos) {
                debug("discarded incomplete attack window");
                continue;
            }
            final RecordingSession session = anchor.recording();
            if (session != null && session.localReplay()) {
                session.recordWindowReady(segment(), now, anchor.sequence());
                continue;
            }
            final int version = session != null ? session.featureVersion() : gateway.featureVersion();
            final RotationWindow.ExtractedWindow sample = window.extract(anchor.sequence(), version).orElseThrow();
            if (session != null) {
                session.addSample(sample.features());
            } else if (gateway.canInfer() && (quotaGateUntil == 0 || now - quotaGateUntil >= 0
                    || sample.energy() >= gateMinEnergy)) {
                submit(anchor.sequence(), anchor.time(), sample.features());
            }
        }
    }

    private void submit(final long sequence, final long attackTime, final double[] features) {
        final CloudGateway target = gateway;
        final long sentGeneration = generation;
        final String name = player.getName();
        final String sampleId = SampleIdentity.forRecording(name, segment(), sequence);
        target.submit(connection, new FeatureSample(sampleId, name, features))
                .whenComplete((answer, error) -> player.runSafely(() -> {
                    if (disconnected || generation != sentGeneration || CloudGateway.current() != target
                            || !shouldModifyPackets() || RecordingSessions.active(player.uuid)
                                    .filter(session -> !session.isClosed() && !session.isPaused()).isPresent()) {
                        return;
                    }
                    if (error != null) {
                        final Throwable cause = error.getCause() != null ? error.getCause() : error;
                        if (cause instanceof CloudContractException contract && contract.status() == 429) {
                            quotaGateUntil = contract.hasQuotaAdvice() ? 0 : System.nanoTime() + quotaCooldownNanos;
                        }
                        debug("discarded cloud verdict: " + cause.getMessage());
                        return;
                    }
                    apply(target, answer, attackTime);
                }));
    }

    private void apply(final CloudGateway target, final CloudGateway.Answer answer, final long attackTime) {
        if (System.nanoTime() - answer.deadline() >= 0
                || answer.generation() < Math.max(modelGeneration, target.deploymentGeneration())) {
            return;
        }
        if (answer.generation() != modelGeneration || !answer.modelId().equals(modelId)) {
            votes.clear();
            modelGeneration = answer.generation();
            modelId = answer.modelId();
        }

        final VerdictLabel label = answer.verdict().verdict();
        votes.add(label, attackTime);
        if (votes.shouldFlag()) {
            if (target.shadow()) {
                target.recordShadowAlert();
                votes.clear();
            } else if (flagAndAlert("cloud votes=" + votes.cheatVotes() + "/" + votes.size())) {
                votes.clear();
                if (mitigateDamageMs > 0) player.mitigateDamage(mitigateDamageMs);
            }
        } else if (!target.shadow() && label == VerdictLabel.LEGIT_LIKE) {
            reward();
        }
    }

    public void disconnect() {
        disconnected = true;
        final CloudGateway current = CloudGateway.current();
        if (current != null) {
            current.discard(connection);
        }
    }

    private void reset() {
        generation++;
        if (gateway != null) {
            gateway.discard(connection);
        }
        window.clear();
        pendingAnchors.clear();
        votes.clear();
        lastAnchor = -1;
        modelId = null;
        modelGeneration = 0;
        quotaGateUntil = 0;
    }

    private String segment() {
        return connection + "-" + generation;
    }

    private void debug(final String message) {
        if (debugLog) {
            LogUtil.info("[AnalysisA] " + player.getName() + " " + message);
        }
    }
}
