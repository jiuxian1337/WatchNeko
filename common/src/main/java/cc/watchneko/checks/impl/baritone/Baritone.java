package cc.watchneko.checks.impl.baritone;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockBreak;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import cc.watchneko.utils.math.GrimMath;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

// Implements the mining and placement aim rules from BaritoneRemover, commit 4ddb1f9.
@CheckData(name = "Baritone", description = "Repeated automated mining and placement aim patterns", setback = -1)
public final class Baritone extends Check {
    private static final double MAX_MINING_MOVEMENT_SQUARED = 0.05 * 0.05;
    private static final long TRAVERSE_WINDOW = TimeUnit.SECONDS.toNanos(90);
    private static final int MAX_LOOK_SAMPLES = 32;
    private static final long PLACEMENT_HISTORY_MILLIS = 500;
    private static final long PLACEMENT_ACTION_MILLIS = 150;
    private static final long CONFIRMATION_WINDOW = TimeUnit.SECONDS.toNanos(1);
    private static final int MAX_PENDING_PLACEMENTS = 16;

    private volatile boolean configEnabled = true;
    private boolean appliedEnabled = true;
    private final Window approachWindow = new Window(10, 12, 60, 8);
    private final Window placementWindow = new Window(8, 8, 45, 0);
    private final Window traverseWindow = new Window(4, 4, 90, 0);
    private final Window holdWindow = new Window(12, 15, 90, 8);
    private final Deque<Look> looks = new ArrayDeque<>(MAX_LOOK_SAMPLES);
    private final Deque<Placement> pendingPlacements = new ArrayDeque<>();

    private UUID world;
    private long lastTeleport;
    private boolean havePosition;
    private MiningSession mining;
    private Long previousTraverseBatch;
    private Long aimedDig;

    public Baritone(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager configManager) {
        configEnabled = configManager.getBooleanElse("Baritone.enabled", true);
    }

    public boolean isConfiguredEnabled() {
        return configEnabled;
    }

    public void onMovement(boolean hasPosition, boolean hasLook) {
        if (!updateContext() || player.packetStateData.lastPacketWasOnePointSeventeenDuplicate) return;
        havePosition |= hasPosition;
        if (!hasLook || !havePosition) return;
        double eyeHeight = eyeHeight();
        if (!Double.isFinite(eyeHeight) || !Float.isFinite(player.xRot)
                || !Float.isFinite(player.yRot) || Math.abs(player.yRot) > 90) {
            clearLookAndMining();
            return;
        }
        long now = System.nanoTime();
        Look currentLook = new Look(player.x, player.y, player.z, eyeHeight, player.xRot, player.yRot, now);
        while (!looks.isEmpty() && now - looks.getFirst().nanos()
                > TimeUnit.MILLISECONDS.toNanos(PLACEMENT_HISTORY_MILLIS)) {
            looks.removeFirst();
        }
        if (looks.size() == MAX_LOOK_SAMPLES) looks.removeFirst();
        looks.addLast(currentLook);
        if (mining != null) {
            if (mining.expired(now)) mining = null;
            else mining.add(currentLook);
        }
    }

    public void onDig(BlockBreak block, boolean accepted, long now) {
        if (!updateContext()) return;
        if (!accepted) {
            mining = null;
            return;
        }
        switch (block.action) {
            case START_DIGGING -> {
                mining = new MiningSession(block.position, now);
                checkMiningAim(block, now);
            }
            case CANCELLED_DIGGING -> {
                if (mining != null && mining.isTarget(block.position)) mining = null;
            }
            case FINISHED_DIGGING -> {
                MiningSession session = mining;
                mining = null;
                if (session != null && session.matches(block.position, now)) {
                    Batch traverse = traverseWindow.add(block.position, 0, now);
                    if (traverse != null) {
                        boolean confirmed = aimedDig != null && now - aimedDig <= TRAVERSE_WINDOW
                                || previousTraverseBatch != null && now - previousTraverseBatch <= TRAVERSE_WINDOW;
                        previousTraverseBatch = confirmed ? null : now;
                        if (confirmed) report("C", traverse);
                    }
                }
            }
            default -> {}
        }
    }

    private void checkMiningAim(BlockBreak block, long now) {
        Look currentLook = looks.peekLast();
        Look previousLook = previousLook();
        Aim aim = null;
        if (fresh(previousLook, currentLook, now, 300, 200)
                && stableMiningPosition(previousLook, currentLook, player.x, player.y, player.z, eyeHeight())) {
            aim = miningAim(previousLook, currentLook, block.position, block.face);
        }
        boolean matchedApproach = aim != null && now - currentLook.nanos() <= TimeUnit.MILLISECONDS.toNanos(250)
                && aim.miningApproach();
        boolean matchedHold = aim != null && aim.miningHold();
        if (matchedApproach || matchedHold) aimedDig = now;
        report("A", approachWindow.add(block.position, matchedApproach ? aim.expectedPitch() : Double.NaN, now));
        report("D", holdWindow.add(block.position, matchedHold ? aim.expectedPitch() : Double.NaN, now));
    }

    public void onPlaceRequest(BlockPlace block) {
        if (!updateContext() || !block.isBlock || !block.hasPlacementPosition()) return;
        BlockFace face = block.getFace();
        if (!validFace(face)) return;
        long now = System.nanoTime();
        Vector3i placed = block.getPlacedBlockPos();
        Aim match = matchPlacement(block.position, placed, face, player.x, player.y, player.z, eyeHeight(), now);
        expirePlacements(now);
        if (pendingPlacements.size() == MAX_PENDING_PLACEMENTS) pendingPlacements.removeFirst();
        pendingPlacements.addLast(new Placement(block.position, placed, match, now));
    }

    public void onPlaceConfirmed(UUID eventWorld, Vector3i support, Vector3i placed, long now) {
        if (!updateContext() || !world.equals(eventWorld)) return;
        expirePlacements(now);
        Placement match = null;
        boolean ambiguous = false;
        for (Iterator<Placement> it = pendingPlacements.iterator(); it.hasNext(); ) {
            Placement candidate = it.next();
            if (now - candidate.nanos() >= 0 && candidate.support().equals(support) && candidate.placed().equals(placed)) {
                it.remove();
                ambiguous |= match != null;
                match = candidate;
            }
        }
        if (match != null && !ambiguous && match.aim() != null) {
            report("B", placementWindow.add(support, 0, now));
        }
    }

    private Look previousLook() {
        if (looks.size() < 2) return null;
        Iterator<Look> history = looks.descendingIterator();
        history.next();
        return history.next();
    }

    private Aim matchPlacement(Vector3i support, Vector3i placed, BlockFace face,
                               double x, double y, double z, double eyeHeight, long now) {
        Look current = looks.peekLast();
        if (current == null || current.eyeHeight() != eyeHeight || support.equals(placed)) return null;
        Look actionLook = new Look(x, y, z, eyeHeight, current.yaw(), current.pitch(), current.nanos());
        Iterator<Look> history = looks.descendingIterator();
        history.next();
        while (history.hasNext()) {
            Look previous = history.next();
            if (fresh(previous, actionLook, now, PLACEMENT_ACTION_MILLIS, PLACEMENT_HISTORY_MILLIS)) {
                Aim candidate = placementAim(previous, actionLook, support, face);
                if (candidate.placementSnap()) return candidate;
            }
        }
        return null;
    }

    private void expirePlacements(long now) {
        while (!pendingPlacements.isEmpty() && now - pendingPlacements.getFirst().nanos() > CONFIRMATION_WINDOW) {
            pendingPlacements.removeFirst();
        }
    }

    private boolean updateContext() {
        boolean enabled = configEnabled;
        if (!enabled || !isEnabled() || isExemptPermission() || player.disableGrim
                || player.inVehicle() || player.isFlying || player.isGliding || player.isInBed
                || player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR
                || player.packetStateData.lastPacketWasTeleport || player.packetStateData.horseInteractCausedForcedRotation
                || player.getSetbackTeleportUtil().shouldBlockMovement()) {
            if (world != null) {
                clear();
                world = null;
            }
            return false;
        }
        UUID currentWorld = player.getWorldUID();
        if (currentWorld == null || !currentWorld.equals(world)
                || lastTeleport != player.lastServerTeleport || enabled != appliedEnabled) {
            clear();
            world = currentWorld;
            lastTeleport = player.lastServerTeleport;
            appliedEnabled = enabled;
        }
        return world != null;
    }

    private double eyeHeight() {
        double[] heights = player.getPossibleEyeHeights();
        return heights == null || heights.length == 0 ? Double.NaN : heights[0];
    }

    private void clear() {
        havePosition = false;
        clearLookAndMining();
        approachWindow.clear();
        placementWindow.clear();
        traverseWindow.clear();
        aimedDig = null;
        previousTraverseBatch = null;
        holdWindow.clear();
        pendingPlacements.clear();
    }

    private void clearLookAndMining() {
        looks.clear();
        mining = null;
    }

    private void report(String pattern, Batch batch) {
        if (batch == null) return;
        String verbose = "pattern=" + pattern + ", targets=" + batch.matches() + "/" + batch.samples();
        if (batch.pitchSpread() > 0) {
            verbose += String.format(Locale.ROOT, ", pitch-spread=%.2f", batch.pitchSpread());
        }
        flagAndAlert(verbose);
    }

    private record Look(double x, double y, double z, double eyeHeight, float yaw, float pitch, long nanos) {
        double distanceSquared(double otherX, double otherY, double otherZ) {
            double dx = x - otherX;
            double dy = y - otherY;
            double dz = z - otherZ;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    private record Aim(double yawError, double pitchError, double previousYawError, double previousPitchError,
                       double distance, double turn, double expectedPitch) {
        private boolean inRange() {
            return distance >= 1.0 && distance <= 5.25;
        }

        private boolean preciseMiningAim() {
            return inRange() && yawError <= 1.2 && pitchError <= 0.12;
        }

        boolean miningApproach() {
            return preciseMiningAim() && Math.hypot(previousYawError, previousPitchError) >= 3.0 && turn >= 3.0;
        }

        boolean miningHold() {
            return preciseMiningAim() && previousYawError <= 1.2 && previousPitchError <= 0.12;
        }

        boolean placementSnap() {
            return inRange() && Math.hypot(yawError, pitchError) <= 0.8
                    && Math.hypot(previousYawError, previousPitchError) >= 2.25 && turn >= 2.0;
        }
    }

    private static boolean fresh(Look previous, Look current, long now, long maxActionMillis, long maxTurnMillis) {
        return previous != null && current != null && now - current.nanos() >= 0
                && now - current.nanos() <= TimeUnit.MILLISECONDS.toNanos(maxActionMillis)
                && current.nanos() - previous.nanos() >= 0
                && current.nanos() - previous.nanos() <= TimeUnit.MILLISECONDS.toNanos(maxTurnMillis)
                && previous.eyeHeight() == current.eyeHeight();
    }

    private static boolean stableMiningPosition(Look previous, Look current, double x, double y, double z, double eyeHeight) {
        return current.eyeHeight() == eyeHeight
                && current.distanceSquared(previous.x(), previous.y(), previous.z()) <= MAX_MINING_MOVEMENT_SQUARED
                && current.distanceSquared(x, y, z) <= MAX_MINING_MOVEMENT_SQUARED;
    }

    private static Aim miningAim(Look previous, Look current, Vector3i target, BlockFace face) {
        double x = target.x + 0.5;
        double y = target.y + 0.5;
        double z = target.z + 0.5;
        Aim center = aimAt(previous, current, x, y, z);
        if (!validFace(face)) return center;
        Aim side = aimAt(previous, current, x + face.getModX() * 0.5,
                y + face.getModY() * 0.5, z + face.getModZ() * 0.5);
        return Math.hypot(side.yawError(), side.pitchError()) < Math.hypot(center.yawError(), center.pitchError())
                ? side : center;
    }

    private static Aim placementAim(Look previous, Look current, Vector3i support, BlockFace face) {
        Angles expected = anglesTo(current, support.x + 0.5 + face.getModX() * 0.5,
                support.y + 0.25 + face.getModY() * 0.5, support.z + 0.5 + face.getModZ() * 0.5);
        return aim(previous, current, expected, expected);
    }

    private static boolean validFace(BlockFace face) {
        return face != null && face != BlockFace.OTHER
                && Math.abs(face.getModX()) + Math.abs(face.getModY()) + Math.abs(face.getModZ()) == 1;
    }

    private static Aim aimAt(Look previous, Look current, double targetX, double targetY, double targetZ) {
        Angles before = anglesTo(previous, targetX, targetY, targetZ);
        Angles now = anglesTo(current, targetX, targetY, targetZ);
        return aim(previous, current, before, now);
    }

    private static Aim aim(Look previous, Look current, Angles before, Angles now) {
        return new Aim(yawDistance(current.yaw(), now.yaw()), Math.abs(current.pitch() - now.pitch()),
                yawDistance(previous.yaw(), before.yaw()), Math.abs(previous.pitch() - before.pitch()),
                now.distance(), yawDistance(previous.yaw(), current.yaw()) + Math.abs(previous.pitch() - current.pitch()),
                now.pitch());
    }

    private static Angles anglesTo(Look frame, double targetX, double targetY, double targetZ) {
        double x = targetX - frame.x();
        double y = frame.y() + frame.eyeHeight() - targetY;
        double z = targetZ - frame.z();
        double horizontal = Math.hypot(x, z);
        return new Angles((float) Math.toDegrees(Math.atan2(-x, z)),
                (float) Math.toDegrees(Math.atan2(y, horizontal)), Math.hypot(horizontal, y));
    }

    private static double yawDistance(float first, float second) {
        return Math.abs(GrimMath.wrapAngleTo180(first - second));
    }

    private record Angles(float yaw, float pitch, double distance) {}

    private record Batch(int matches, int samples, double pitchSpread) {}

    private record Sample(double pitch, long nanos) {}

    private record Placement(Vector3i support, Vector3i placed, Aim aim, long nanos) {}

    private static final class Window {
        private final Map<Vector3i, Sample> samples = new LinkedHashMap<>();
        private final int required;
        private final int capacity;
        private final long maxAge;
        private final double minimumPitchSpread;

        private Window(int required, int capacity, long seconds, double minimumPitchSpread) {
            this.required = required;
            this.capacity = capacity;
            this.maxAge = TimeUnit.SECONDS.toNanos(seconds);
            this.minimumPitchSpread = minimumPitchSpread;
        }

        private Batch add(Vector3i target, double pitch, long now) {
            samples.values().removeIf(sample -> now - sample.nanos() > maxAge);
            if (samples.containsKey(target)) return null;
            samples.put(target, new Sample(pitch, now));
            if (samples.size() > capacity) samples.remove(samples.keySet().iterator().next());
            if (samples.size() < required) return null;
            int matches = 0;
            double lowest = Double.POSITIVE_INFINITY;
            double highest = Double.NEGATIVE_INFINITY;
            for (Sample sample : samples.values()) {
                if (Double.isFinite(sample.pitch())) {
                    matches++;
                    lowest = Math.min(lowest, sample.pitch());
                    highest = Math.max(highest, sample.pitch());
                }
            }
            double spread = highest - lowest;
            if (matches < required || spread < minimumPitchSpread) return null;
            Batch batch = new Batch(matches, samples.size(), spread);
            clear();
            return batch;
        }

        private void clear() {
            samples.clear();
        }
    }

    private static final class MiningSession {
        private final Vector3i target;
        private final long started;
        private Look previous;
        private int count;
        private double positiveYawTravel;
        private double negativeYawTravel;
        private int yawDirection;
        private int yawReversals;
        private double pitchTravel;
        private double totalPitch;
        private float minimumPitch = Float.POSITIVE_INFINITY;
        private float maximumPitch = Float.NEGATIVE_INFINITY;

        private MiningSession(Vector3i target, long started) {
            this.target = target;
            this.started = started;
        }

        private boolean isTarget(Vector3i position) {
            return target.equals(position);
        }

        private boolean expired(long now) {
            return now - started > TimeUnit.SECONDS.toNanos(10);
        }

        private void add(Look frame) {
            if (previous != null) {
                double deltaYaw = GrimMath.wrapAngleTo180(frame.yaw() - previous.yaw());
                positiveYawTravel += Math.max(0, deltaYaw);
                negativeYawTravel += Math.max(0, -deltaYaw);
                if (Math.abs(deltaYaw) >= 0.1) {
                    int direction = deltaYaw > 0 ? 1 : -1;
                    if (yawDirection != 0 && direction != yawDirection) yawReversals++;
                    yawDirection = direction;
                }
                pitchTravel += Math.abs(frame.pitch() - previous.pitch());
            }
            previous = frame;
            count++;
            totalPitch += frame.pitch();
            minimumPitch = Math.min(minimumPitch, frame.pitch());
            maximumPitch = Math.max(maximumPitch, frame.pitch());
        }

        private boolean matches(Vector3i position, long now) {
            return isTarget(position) && !expired(now) && now - started >= TimeUnit.MILLISECONDS.toNanos(150)
                    && count >= 10 && yawReversals >= 2 && positiveYawTravel + negativeYawTravel >= 4.0
                    && Math.min(positiveYawTravel, negativeYawTravel) >= 1.0
                    && pitchTravel <= 0.02 && maximumPitch - minimumPitch <= 0.01
                    && Math.abs(totalPitch / count - 26.0) <= 0.75;
        }
    }
}
