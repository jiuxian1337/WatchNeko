package cc.watchneko.checks.impl.pingspoof;

import cc.watchneko.utils.math.LatencyHistogram;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PingSpoofEvidenceTest {
    @Test
    void requiresDistinctRecentReceiptsAndConsumesEachAlert() {
        var evidence = new PingSpoofC.Evidence();
        assertFalse(evidence.add(1, 0, 1));
        assertFalse(evidence.add(1, 500, 1));
        assertFalse(evidence.add(2, 1000, 1));
        assertTrue(evidence.add(3, 1500, 1));
        assertFalse(evidence.add(4, 2000, 1));
        assertFalse(evidence.add(5, 10000, 1));
        assertFalse(evidence.add(6, 10500, 1));
        assertTrue(evidence.add(7, 11000, 1));
    }

    @Test
    void empiricalTailSeparatesOutliersFromSteadyLatency() {
        var histogram = new LatencyHistogram();
        for (int sample = 0; sample < 40; sample++) histogram.addLatency(140 + sample % 10);
        assertTrue(histogram.upperTailProbability(140) > 0.9);
        assertTrue(histogram.upperTailProbability(320) < 0.05);
    }
}
