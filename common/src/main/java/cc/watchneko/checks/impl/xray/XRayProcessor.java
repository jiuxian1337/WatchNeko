package cc.watchneko.checks.impl.xray;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.Check;
import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementBlockShapes;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3i;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Associates server-confirmed block changes with accepted digging requests on the player's packet thread. */
public final class XRayProcessor {
    private static final long DIG_EXPIRY = TimeUnit.SECONDS.toNanos(10);
    private static final long CONFIRMATION_EXPIRY = TimeUnit.SECONDS.toNanos(3);
    private static final int MAX_PENDING = 128;

    private final PlayerData player;
    private final XRayA blast;
    private final XRayB path;
    private final XRayC smallVeins;
    private final Map<Vector3i, DigRequest> digging = new LinkedHashMap<>();
    private final ArrayDeque<PendingBreak> pending = new ArrayDeque<>();
    private XRaySettings settings;
    private UUID world;
    private long lastTeleport;

    public XRayProcessor(PlayerData player, XRayA blast, XRayB path, XRayC smallVeins) {
        this.player = player;
        this.blast = blast;
        this.path = path;
        this.smallVeins = smallVeins;
    }

    /** Check the acknowledged view and latest sent blocks before this dig changes the prediction. */
    public boolean isEnclosedTarget(XRaySettings generation, Vector3i position, WrappedBlockState target) {
        String material = XRaySettings.materialName(target.getType().getName());
        if (!(enabled(blast, generation.blast().targets()) && generation.blast().targets().includes(material))
                && !(enabled(path, generation.path().targets()) && generation.path().targets().includes(material))
                && !(enabled(smallVeins, generation.smallVeins().targets()) && generation.smallVeins().targets().includes(material))) {
            return false;
        }
        var worldView = player.compensatedWorld;
        if (worldView.getServerSentBlockId(position.x, position.y, position.z) != target.getGlobalId()) return false;
        for (Vector3i neighbor : MiningGeometry.faces(position)) {
            WrappedBlockState cover = worldView.getBlock(neighbor);
            if (!cover.getType().isBlocking() || worldView.getServerSentBlockId(neighbor.x, neighbor.y, neighbor.z) != cover.getGlobalId()
                    || !MovementBlockShapes.interaction(player, StateTypes.AIR, cover, neighbor.x, neighbor.y, neighbor.z).isFullBlock()) {
                return false;
            }
        }
        return true;
    }

    public void onDig(XRaySettings generation, Vector3i position, DiggingAction action, boolean accepted, long now, boolean enclosed) {
        if (!updateContext() || settings != generation) return;
        drain(now);
        DigRequest previous = digging.remove(position);
        if (accepted && action != DiggingAction.CANCELLED_DIGGING) {
            if (digging.size() == MAX_PENDING) digging.remove(digging.keySet().iterator().next());
            digging.put(position, DigRequest.accepted(action, previous, now, enclosed));
        }
    }

    public void capture(PendingBreak change) {
        if (!updateContext() || settings != change.settings) return;
        if (world != null && !world.equals(change.world)) {
            reset();
        }
        world = change.world;
        drain(change.nanos);
        DigRequest request = digging.remove(change.position);
        change.dig = request != null && request.isRecent(change.nanos) ? request : null;
        if (pending.size() == MAX_PENDING) {
            clearPending();
            interruptSampling();
        }
        change.queued = true;
        pending.addLast(change);
    }

    public void complete(PendingBreak change, @Nullable MiningSample sample, boolean uncertain) {
        if (!updateContext() || !change.queued || change.completed) return;
        change.sample = sample;
        change.uncertain = uncertain;
        change.completed = true;
        drain(System.nanoTime());
    }

    public void reset() {
        world = null;
        digging.clear();
        clearPending();
        blast.resetSampling();
        path.resetSampling();
        smallVeins.resetSampling();
    }

    private void clearPending() {
        for (PendingBreak change : pending) change.queued = false;
        pending.clear();
    }

    private void drain(long now) {
        while (!pending.isEmpty()) {
            PendingBreak change = pending.peekFirst();
            boolean expired = now - change.nanos >= CONFIRMATION_EXPIRY;
            if (!change.completed && !expired) return;
            pending.removeFirst();
            change.queued = false;
            if (expired || change.uncertain || (change.sample != null && change.dig == null)) {
                interruptSampling();
                continue;
            }
            if (change.sample == null) continue;
            Long enclosedStart = change.dig.enclosedStart;
            if (enclosedStart != null && change.nanos - enclosedStart > DIG_EXPIRY) enclosedStart = null;
            if (enabled(blast, settings.blast().targets())) {
                blast.observe(settings.blast(), world, change.position, change.nanos, change.sample, enclosedStart);
            }
            if (enabled(path, settings.path().targets())) {
                path.observe(settings.path(), world, change.position, change.nanos, change.sample, enclosedStart);
            }
            if (enabled(smallVeins, settings.smallVeins().targets())) {
                smallVeins.observe(settings.smallVeins(), world, change.position, change.nanos, change.sample, enclosedStart);
            }
        }
    }

    private void interruptSampling() {
        path.interruptPath();
        smallVeins.interruptStreak();
    }

    private boolean updateContext() {
        XRaySettings current = WatchNekoAPI.INSTANCE.getConfigManager().getXRaySettings();
        if (settings != current || lastTeleport != player.lastServerTeleport) {
            reset();
            settings = current;
            lastTeleport = player.lastServerTeleport;
        }
        if (current != null && !player.disableGrim
                && (player.gamemode == GameMode.SURVIVAL || player.gamemode == GameMode.ADVENTURE)
                && (enabled(blast, current.blast().targets()) || enabled(path, current.path().targets())
                || enabled(smallVeins, current.smallVeins().targets()))) {
            return true;
        }
        if (world != null || !digging.isEmpty()) reset();
        return false;
    }

    private static boolean enabled(Check check, XRaySettings.Targets targets) {
        return targets.enabled() && check.isEnabled() && !check.isExemptPermission();
    }

    record DigRequest(long nanos, @Nullable Long enclosedStart) {
        boolean isRecent(long now) {
            return now - nanos >= 0 && now - nanos <= DIG_EXPIRY;
        }

        static DigRequest accepted(DiggingAction action, @Nullable DigRequest previous, long now, boolean enclosed) {
            Long start = null;
            if (action == DiggingAction.START_DIGGING) {
                if (enclosed) start = now;
            } else if (previous != null && previous.isRecent(now)) {
                start = previous.enclosedStart;
            }
            return new DigRequest(now, start);
        }
    }

    public static final class PendingBreak {
        private final XRaySettings settings;
        private final UUID world;
        private final Vector3i position;
        private final long nanos;
        private boolean queued;
        private @Nullable DigRequest dig;
        private boolean completed;
        private boolean uncertain;
        private MiningSample sample;

        public PendingBreak(XRaySettings settings, UUID world, Vector3i position, long nanos) {
            this.settings = settings;
            this.world = world;
            this.position = position;
            this.nanos = nanos;
        }
    }
}
