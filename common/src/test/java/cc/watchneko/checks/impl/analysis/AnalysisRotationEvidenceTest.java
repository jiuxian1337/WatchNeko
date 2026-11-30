package cc.watchneko.checks.impl.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalysisRotationEvidenceTest {
    @Test
    void aSingleReturnToLevelDoesNotMeetRepeatedSnapEvidence() {
        var snaps = new AnalysisB.PitchSnaps();
        assertFalse(snaps.add(0.15f, 0, -3.6f, 1));
        assertFalse(snaps.add(0.15f, 0, -3.6f, 2));
        assertFalse(snaps.add(0.15f, 0, -3.6f, 3));
        assertTrue(snaps.add(12.3f, 0, -4, 4));
        assertFalse(snaps.add(8.5f, 0, -4, 4));
    }

    @Test
    void equalValueFrequenciesNeedMatchingOrder() {
        List<Float> first = List.of(1f, 4f, 2f, 5f, 3f);
        assertFalse(AnalysisM.repeatsInOrder(first, List.of(5f, 4f, 3f, 2f, 1f)));
        assertTrue(AnalysisM.repeatsInOrder(first, List.of(2f, 8f, 4f, 10f, 6f)));
        var stationaryPitch = List.of(0f, 0f, 0f, 0f, 0f);
        assertTrue(AnalysisM.repeatsMotion(first, stationaryPitch, first, stationaryPitch));
        assertFalse(AnalysisM.repeatsMotion(stationaryPitch, stationaryPitch, stationaryPitch, stationaryPitch));
    }
}
