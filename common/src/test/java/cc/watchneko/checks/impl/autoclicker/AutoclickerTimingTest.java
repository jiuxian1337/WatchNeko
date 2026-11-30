package cc.watchneko.checks.impl.autoclicker;

import cc.watchneko.utils.math.Statistics;
import com.github.retrooper.packetevents.util.Vector3i;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class AutoclickerTimingTest {
    @Test
    void estimatesExcessKurtosisAndNegativeMaxima() {
        assertEquals(-0.1, Statistics.getMax(List.of(-1, -0.5, -0.1)));
        assertEquals(-6, Statistics.getKurtosis(List.of(1, 1, 2, 2)), 1e-9);
        assertEquals(-6, Statistics.getKurtosis(List.of(6, 6, 12, 12)), 1e-9);
    }

    @Test
    void identifiesOrderedRepeatsAndShortRegularRuns() {
        var exact = new AutoclickerA.Timing(20, 5, 1250, 0.04, 0.06);
        long now = 0;
        exact.add(now);
        for (int sample = 1; sample < 40; sample++) {
            assertNull(exact.add(now += 67_000_000));
        }
        assertNotNull(exact.add(now + 67_000_000));

        var repeating = new AutoclickerA.Timing(20, 5, 1250, 0.04, 0.06);
        var shuffled = new AutoclickerA.Timing(20, 5, 1250, 0.04, 0.06);
        List<Integer> intervals = new ArrayList<>(Collections.nCopies(10, 70));
        intervals.addAll(Collections.nCopies(10, 130));
        Collections.shuffle(intervals, new Random(7));
        long repeatedAt = 0;
        long shuffledAt = 0;
        repeating.add(repeatedAt);
        shuffled.add(shuffledAt);
        String match = null;
        for (int window = 0; window < 5; window++) {
            List<Integer> permuted = new ArrayList<>(intervals);
            Collections.shuffle(permuted, new Random(window + 81));
            for (int sample = 0; sample < intervals.size(); sample++) {
                match = repeating.add(repeatedAt += intervals.get(sample) * 1_000_000L);
                assertNull(shuffled.add(shuffledAt += permuted.get(sample) * 1_000_000L));
            }
        }
        assertEquals("repeating ordered click intervals", match);
    }

    @Test
    void releasesAlignedToClientTicksDoNotBuildRegularityEvidence() {
        var timing = new AutoclickerA.Timing(20, 5, 1250, 0.04, 0.06);
        long now = 0;
        timing.add(now);
        for (int sample = 0; sample < 120; sample++) {
            assertNull(timing.add(now += (50 + sample % 7 - 3) * 1_000_000L));
        }
    }

    @Test
    void adjacentDifferencesKeepOnlyTheCurrentBoundedWindow() {
        var cadence = new AutoclickerC.Cadence();
        long now = 0;
        assertNull(cadence.click(now));
        for (int interval = 0; interval < 128; interval++) {
            now += nanos(78 + interval % 3);
            assertNull(cadence.click(now));
        }
        now += nanos(500);
        assertNull(cadence.click(now));
        for (int interval = 0; interval < 191; interval++) {
            now += nanos(81 + interval % 2);
            assertNull(cadence.click(now));
        }
        var match = cadence.click(now + nanos(81));
        assertNotNull(match);
        assertEquals("stable-differences", match.pattern());
    }

    @Test
    void repeatedUpperEdgeCanBeDetectedWithVariableIntervals() {
        var cadence = new AutoclickerC.Cadence();
        int[] gaps = {60, 95, 130, 95};
        long now = 0;
        assertNull(cadence.click(now));
        for (int interval = 0; interval < 191; interval++) {
            now += nanos(gaps[interval % gaps.length]);
            assertNull(cadence.click(now));
        }
        var match = cadence.click(now + nanos(gaps[191 % gaps.length]));
        assertNotNull(match);
        assertEquals("repeat-upper-edge", match.pattern());
    }

    @Test
    void combatCadenceSkipsAnEightCpsRhythmQuantizedToClientTicks() {
        var cadence = new AutoclickerC.Cadence();
        long now = 0;
        assertNull(cadence.click(now));
        for (int click = 0; click < 192; click++) {
            now += nanos((click % 2 == 0 ? 100 : 150) + click % 3 - 1);
            assertNull(cadence.click(now));
        }
    }

    @Test
    void missingMiningSwingsAreEvaluatedAfterTheCancelTick() {
        var timing = new AutoclickerD.MiningCadence();
        var block = new Vector3i(1, 60, 1);
        for (int index = 0; index < 48; index++) {
            assertNull(timing.start(block, 41, true, nanos(index * 75)));
            timing.abort(block, 41);
            timing.tick();
        }
        var match = timing.start(block, 41, true, nanos(48 * 75));
        assertNotNull(match);
        assertEquals("missing-swings", match.pattern());
    }

    @Test
    void miningCadenceDiscardsChangedTargetsAndInstantBreaks() {
        var timing = new AutoclickerD.MiningCadence();
        var first = new Vector3i(1, 60, 1);
        var second = new Vector3i(2, 60, 1);
        for (int index = 0; index < 80; index++) {
            var position = (index & 1) == 0 ? first : second;
            assertNull(timing.start(position, 41, index % 5 != 0, nanos(index * 75)));
            timing.swing();
            timing.abort(position, 41);
            timing.tick();
        }
    }

    @Test
    void regularMiningCancellationsWithSwingsAreNotEvidence() {
        var timing = new AutoclickerD.MiningCadence();
        var block = new Vector3i(1, 60, 1);
        for (int index = 0; index <= 48; index++) {
            assertNull(timing.start(block, 41, true, nanos(index * 100L)));
            timing.swing();
            timing.abort(block, 41);
            timing.tick();
        }
    }

    @Test
    void rightClickCountsModernFallbackOnceAndSkipsHoldCadence() {
        var fast = new AutoclickerE.RightClicks();
        var held = new AutoclickerE.RightClicks();
        for (int index = 0; index < 96; index++) {
            assertNull(fast.click(AutoclickerE.Mode.BLOCK, nanos(index * 75)));
            assertNull(fast.click(AutoclickerE.Mode.ITEM, nanos(index * 75 + 1)));
            assertNull(held.click(AutoclickerE.Mode.BLOCK, nanos(index * 200)));
        }
        var match = fast.click(AutoclickerE.Mode.BLOCK, nanos(96 * 75));
        assertNotNull(match);
        assertEquals(75, match.mean());
    }

    @Test
    void rightClickCadenceSkipsASingleClientTickRhythm() {
        var clicks = new AutoclickerE.RightClicks();
        for (int index = 0; index <= 96; index++) {
            assertNull(clicks.click(AutoclickerE.Mode.BLOCK, nanos(index * 50L + index % 3)));
        }
    }

    private static long nanos(long millis) {
        return millis * 1_000_000;
    }
}
