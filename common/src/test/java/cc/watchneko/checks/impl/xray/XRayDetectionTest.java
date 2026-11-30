package cc.watchneko.checks.impl.xray;

import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static cc.watchneko.checks.impl.xray.MiningSample.Discovery.FIRST;
import static cc.watchneko.checks.impl.xray.MiningSample.Discovery.PREVIOUS;
import static cc.watchneko.checks.impl.xray.MiningSample.Discovery.UNKNOWN;
import static cc.watchneko.checks.impl.xray.MiningSample.Environment.ENCLOSED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XRayDetectionTest {
    private static final XRaySettings.Environment ENVIRONMENT = new XRaySettings.Environment(3, 14, 5, 14, 14);
    private static final UUID MINER = new UUID(0, 1);

    @Test
    void repeatedHitsInTheSameBlastCountOnce() {
        var config = new XRaySettings.Blast(targets(2), 600, 1, 0.1, 2, 8, 2);
        var window = new XRayA.Window();
        for (int sample = 0; sample < 8; sample++) {
            assertNull(addBlast(window, sample, sample < 4 ? 1 : 0, true, config));
        }
        assertNull(addBlast(window, 20, 2, true, config));
        assertNull(addBlast(window, 21, 3, false, config));
        assertNull(addBlast(window, 22, 3, true, config));
        for (int sample = 23; sample < 27; sample++) assertNull(addBlast(window, sample, 0, false, config));
        assertEquals(new XRayA.Result(2, 8, 2), addBlast(window, 27, 0, false, config));
    }

    @Test
    void rateThresholdIsStrictAndWindowsExpire() {
        var config = new XRaySettings.Blast(targets(1), 600, 1, 0.1, 2, 10, 1);
        var window = new XRayA.Window();
        assertNull(addBlast(window, 0, 1, true, config));
        for (int time = 1; time < 10; time++) assertNull(addBlast(window, time, 0, false, config));
        assertNull(addBlast(window, 100, 2, true, config));
        assertNull(addBlast(window, 101, 3, true, config));
        for (int time = 700; time < 710; time++) assertNull(addBlast(window, time, 0, false, config));
    }

    @Test
    void ignoresTheMinersOwnBlastAndOreTargetedAfterExposure() {
        var config = new XRaySettings.Blast(targets(2), 600, 1, 0.1, 2, 8, 2);
        var window = new XRayA.Window();
        var ownBlast = new MiningSample.BlastExposure(1, true, 3, MINER);
        var exposedOre = new MiningSample.BlastExposure(2, true, 7, null);
        assertNull(window.add(4, ownBlast, MINER, 2L, config));
        assertNull(window.add(9, exposedOre, MINER, 8L, config));
        for (int now = 10; now < 16; now++) assertNull(addBlast(window, now, 0, false, config));
    }

    @Test
    void scanIncludesCornersAndHonorsUnknownCellsAndReadBudget() {
        Vector3i origin = pos(-1, 20, -1);
        Vector3i diagonal = pos(0, 21, 0);
        Set<Vector3i> ores = Set.of(origin, diagonal);
        var full = MiningGeometry.scanVein(origin, 5, 96, point -> cell(ores, point));
        assertTrue(full.complete());
        assertEquals(ores, full.members());
        assertEquals(1, full.faceConnectedSize(origin));

        AtomicInteger reads = new AtomicInteger();
        var limited = MiningGeometry.scanVein(origin, 5, 12, point -> {
            reads.incrementAndGet();
            return cell(ores, point);
        });
        assertEquals(12, reads.get());
        assertFalse(limited.complete());
        assertFalse(MiningGeometry.scanVein(origin, 1, 96, point -> cell(ores, point)).complete());
        assertFalse(MiningGeometry.scanVein(origin, 5, 96, point -> point.equals(origin.add(1, 0, 0))
                ? MiningGeometry.OreCell.UNKNOWN : cell(ores, point)).complete());
    }

    @Test
    void smallVeinStreakSkipsDuplicatesAndBreaksOnLargeOrUnknownVeins() {
        var config = new XRaySettings.SmallVeins(targets(1), 5, 4, 3, 96);
        var streak = new XRayC.Streak();
        assertFalse(streak.add(smallVein(FIRST, 3), -1L, 1, 100, config));
        assertFalse(streak.add(smallVein(PREVIOUS, 1), -1L, 2, 100, config));
        assertFalse(streak.add(smallVein(FIRST, 3), -1L, 3, 100, config));
        assertFalse(streak.add(smallVein(UNKNOWN, 1), -1L, 4, 100, config));
        assertFalse(streak.add(smallVein(FIRST, 2), -1L, 5, 100, config));
        assertFalse(streak.add(smallVein(FIRST, 4), -1L, 6, 100, config));
        assertFalse(streak.add(smallVein(FIRST, 1), -1L, 7, 100, config));
        assertFalse(streak.add(smallVein(FIRST, 2), -1L, 8, 100, config));
        assertTrue(streak.add(smallVein(FIRST, 3), -1L, 9, 100, config));
        assertFalse(streak.add(smallVein(FIRST, 3), -1L, 10, 100, config));
    }

    @Test
    void partialViolationBufferDoesNotSurviveAnIdleSession() {
        var config = new XRaySettings.SmallVeins(targets(2), 5, 4, 3, 96);
        var streak = new XRayC.Streak();
        for (int i = 0; i < 3; i++) assertFalse(streak.add(smallVein(FIRST, 1), -1L, i, 100, config));
        for (int i = 103; i < 108; i++) assertFalse(streak.add(smallVein(FIRST, 1), -1L, i, 100, config));
        assertTrue(streak.add(smallVein(FIRST, 1), -1L, 108, 100, config));
    }

    @Test
    void ordinarySmallVeinsDoNotAccumulateAStreak() {
        var config = new XRaySettings.SmallVeins(targets(1), 5, 4, 3, 96);
        var streak = new XRayC.Streak();
        var exposed = smallVein(FIRST, 2);
        var noObservedReveal = new MiningSample.SmallVein(FIRST, 2, 2, ENCLOSED, null);
        for (long now = 2; now <= 8; now++) {
            assertFalse(streak.add(exposed, 1L, now, 100, config));
            assertFalse(streak.add(noObservedReveal, -1L, now, 100, config));
            assertFalse(streak.add(exposed, null, now, 100, config));
        }
    }

    @Test
    void finishingADigPreservesOnlyTheMostRecentEnclosedStart() {
        var enclosed = XRayProcessor.DigRequest.accepted(DiggingAction.START_DIGGING, null, 1, true);
        var finish = XRayProcessor.DigRequest.accepted(DiggingAction.FINISHED_DIGGING, enclosed, 3, false);
        assertEquals(1L, finish.enclosedStart());
        var visibleRestart = XRayProcessor.DigRequest.accepted(DiggingAction.START_DIGGING, enclosed, 2, false);
        assertNull(XRayProcessor.DigRequest.accepted(DiggingAction.FINISHED_DIGGING, visibleRestart, 3, false).enclosedStart());
        assertNull(XRayProcessor.DigRequest.accepted(DiggingAction.FINISHED_DIGGING, null, 3, false).enclosedStart());
    }

    @Test
    void twoBlockHighTunnelAndStairsDoNotCountAlternatingBreaksAsTurnsOrBranches() {
        Set<Vector3i> tunnel = new HashSet<>();
        Set<Vector3i> stairs = new HashSet<>();
        for (int x = 0; x <= 14; x++) {
            tunnel.add(pos(x, 10, 0));
            tunnel.add(pos(x, 11, 0));
            stairs.add(pos(x, 10 + x / 2, 0));
            stairs.add(pos(x, 11 + x / 2, 0));
        }
        var flat = MiningPath.measure(pos(0, 10, 0), pos(15, 10, 0), pos(14, 10, 0), tunnel, 3);
        assertNotNull(flat);
        assertEquals(29, flat.blocks());
        assertEquals(0, flat.turns());
        assertEquals(0, flat.branches());
        assertEquals(0, flat.yShifts());
        assertTrue(flat.straight());

        var upward = MiningPath.measure(pos(0, 10, 0), pos(15, 17, 0), pos(14, 17, 0), stairs, 3);
        assertNotNull(upward);
        assertEquals(0, upward.turns());
        assertEquals(0, upward.branches());
        assertEquals(1, upward.yShifts());
    }

    @Test
    void branchesMustLeaveTheRouteAndUnknownConnectionsCannotScore() {
        Set<Vector3i> path = new HashSet<>();
        for (int x = 1; x <= 6; x++) path.add(pos(x, 10, 0));
        for (int z = 1; z <= 6; z++) path.add(pos(6, 10, z));
        path.add(pos(3, 10, -1));
        path.add(pos(3, 10, -2));
        path.add(pos(1, 10, 1));
        path.add(pos(2, 10, 1));
        Vector3i start = pos(0, 10, 0);
        Vector3i end = pos(6, 10, 7);
        Vector3i opener = pos(6, 10, 6);
        var metrics = MiningPath.measure(start, end, opener, path, 3);
        assertNotNull(metrics);
        assertEquals(1, metrics.turns());
        assertEquals(1, metrics.branches());
        path.remove(pos(6, 10, 2));
        assertNull(MiningPath.measure(start, end, opener, path, 3));
    }

    @Test
    void explorationPitsDoNotChangeTheHeightOfAHorizontallyConnectedTunnel() {
        Set<Vector3i> tunnel = new HashSet<>();
        for (int x = 1; x <= 13; x++) {
            tunnel.add(pos(x, 10, 0));
            tunnel.add(pos(x, 11, 0));
            if (x % 2 == 0) {
                for (int y = 7; y <= 9; y++) tunnel.add(pos(x, y, 0));
            }
        }
        var metrics = MiningPath.measure(pos(0, 10, 0), pos(14, 10, 0), pos(13, 10, 0), tunnel, 3);
        assertNotNull(metrics);
        assertEquals(44, metrics.blocks());
        assertEquals(0, metrics.yShifts());
        assertEquals(0, metrics.branches());
        assertTrue(metrics.straight());
    }

    @Test
    void pathRequiresAnExcavatedOpeningAndFakeCaveOnlyChangesTheContext() {
        var config = new XRaySettings.Path(targets(1), 1000, 100, 10, 0, 6, 4, 3,
                new XRaySettings.FakeCave(true, 10, 1, 20, 0.3, 5, 200));
        var terrain = new XRayB.PathState();
        var plain = new XRayB.PathState();
        var cave = new XRayB.PathState();
        var unsettled = new XRayB.PathState();
        var start = new MiningSample("diamond_ore", new MiningSample.Ore(FIRST, ENCLOSED, ENCLOSED, null, null), null, null);
        assertNull(terrain.observe(config, pos(0, 10, 0), 1, start, null));
        assertNull(plain.observe(config, pos(0, 10, 0), 1, start, null));
        assertNull(cave.observe(config, pos(0, 10, 0), 1, start, null));
        assertNull(unsettled.observe(config, pos(0, 10, 0), 1, start, null));
        var carved = new MiningSample("stone", null, null, new MiningSample.AirSample(12, 24));
        var solid = new MiningSample("stone", null, null, new MiningSample.AirSample(0, 0));
        var open = new MiningSample("stone", null, null, new MiningSample.AirSample(0, 24));
        for (int index = 1; index <= 12; index++) {
            Vector3i block = pos(Math.min(index, 6), 10, Math.max(0, index - 6));
            terrain.observe(config, block, index + 1, carved, null);
            plain.observe(config, block, index + 1, solid, null);
            cave.observe(config, block, index + 1, open, null);
            unsettled.observe(config, block, index + 1, carved, null);
        }
        var endpoint = new MiningSample("diamond_ore", new MiningSample.Ore(FIRST, ENCLOSED, ENCLOSED, null,
                new MiningSample.Reveal(pos(6, 10, 6), 13)), null, null);
        assertNull(unsettled.observe(config, pos(6, 10, 7), 14, start, null));
        var artificial = terrain.observe(config, pos(6, 10, 7), 14, endpoint, 2L);
        var unmarked = plain.observe(config, pos(6, 10, 7), 14, endpoint, null);
        assertNull(cave.observe(config, pos(6, 10, 7), 14, endpoint, null));
        assertNotNull(artificial);
        assertNotNull(unmarked);
        assertEquals(unmarked.metrics(), artificial.metrics());
        assertEquals(0.5, artificial.fakeAirRatio());
        assertTrue(artificial.preTargeted());
        assertFalse(unmarked.preTargeted());
        assertEquals(-1, unmarked.fakeAirRatio());
    }

    private static XRaySettings.Targets targets(double buffer) {
        return new XRaySettings.Targets(true, Set.of("diamond_ore"), ENVIRONMENT, buffer);
    }

    private static XRayA.Result addBlast(XRayA.Window window, long now, long id, boolean exact, XRaySettings.Blast config) {
        var exposure = id == 0 ? MiningSample.BlastExposure.NO_MATCH : new MiningSample.BlastExposure(id, exact, now - 1, null);
        return window.add(now, exposure, MINER, now - 2, config);
    }

    private static MiningSample.SmallVein smallVein(MiningSample.Discovery discovery, int size) {
        return new MiningSample.SmallVein(discovery, size, size, ENCLOSED, new MiningSample.Reveal(pos(2, 20, 0), 0));
    }

    private static MiningGeometry.OreCell cell(Set<Vector3i> ores, Vector3i position) {
        return ores.contains(position) ? MiningGeometry.OreCell.ORE : MiningGeometry.OreCell.OTHER;
    }

    private static Vector3i pos(int x, int y, int z) {
        return new Vector3i(x, y, z);
    }
}
