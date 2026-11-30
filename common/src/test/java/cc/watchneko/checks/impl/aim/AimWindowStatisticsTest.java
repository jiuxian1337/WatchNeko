package cc.watchneko.checks.impl.aim;

import cc.watchneko.utils.aim.AimTargetTraceUtil;
import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.HeadRotation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimWindowStatisticsTest {
    @Test
    void tightAlignmentKeepsFastDetectionAndModerateAlignmentNeedsAnotherWindow() {
        var tight = new AimAlignment(4, 3, 2);
        var near = new AimAlignment(4, 3, 2);
        for (int sample = 1; sample < 4; sample++) {
            assertNull(tight.add(0.1f));
            assertNull(near.add(1.5f));
        }
        assertNotNull(tight.add(0.1f));
        assertNull(near.add(1.5f));
        for (int sample = 1; sample < 4; sample++) assertNull(near.add(1.5f));
        assertNotNull(near.add(1.5f));
    }

    @Test
    void predictionUsesRelativeCoordinatesAndElapsedTicks() {
        var before = new SimpleCollisionBox(1, 64, 2, 1.6, 65.8, 2.6);
        var after = new SimpleCollisionBox(1.2, 64, 2, 1.8, 65.8, 2.6);
        var angles = AimTargetTraceUtil.predictiveRotations(0, 65.6, 0, after, before, 1);

        var translatedBefore = new SimpleCollisionBox(1001, 84, -998, 1001.6, 85.8, -997.4);
        var translatedAfter = new SimpleCollisionBox(1001.2, 84, -998, 1001.8, 85.8, -997.4);
        assertEquals(angles, AimTargetTraceUtil.predictiveRotations(1000, 85.6, -1000, translatedAfter, translatedBefore, 1));
        float bearing = AimTargetTraceUtil.commonRotations(0, 65.6, 0, after).x();
        float slowerPrediction = AimTargetTraceUtil.predictiveRotations(0, 65.6, 0, after, before, 2).x();
        assertTrue(angles.x() < slowerPrediction && slowerPrediction < bearing);
    }

    @Test
    void extremeDeviationUsesTheOtherChunksAsReference() {
        assertTrue(AimE.hasIsolatedSpike(List.of(0.2, 0.3, 0.4, 0.5, 5.0)));
        assertFalse(AimE.hasIsolatedSpike(List.of(0.2, 0.3, 0.4, 4.0, 5.0)));
        assertFalse(AimE.hasIsolatedSpike(List.of(0.001, 0.002, 0.05)));
    }

    @Test
    void unchangedPitchNeedsEvidenceOfAHorizontalLock() {
        var steadyHuman = new AimS.TrackingSample(15_000, 1.5, 0.12);
        assertFalse(AimS.locked(List.of(steadyHuman, steadyHuman, steadyHuman), 1000));
        var left = new AimS.TrackingSample(15_000, -1.5, 0.08);
        var right = new AimS.TrackingSample(15_000, 1.5, 0.10);
        assertTrue(AimS.locked(List.of(left, right, left), 1000));
    }

    @Test
    void aimjMeasuresYawAcrossTheWrapAndIgnoresPitch() {
        var rotation = new RotationUpdate(new HeadRotation(359, 5), new HeadRotation(6, 5), -353, 0);
        assertEquals(7f, AimJ.yawMagnitude(rotation));
        var pitch = new RotationUpdate(new HeadRotation(10, 5), new HeadRotation(10, 35), 0, 30);
        assertEquals(0f, AimJ.yawMagnitude(pitch));
    }

    @Test
    void aimdCentersTheSameSamplesUsedForDeviationAndCorrelation() {
        assertEquals(1, AimD.countOutliers(List.of(-1f, -1f, -1f, -5f)));
        assertEquals(0, AimD.countOutliers(List.of(-3f, -3f, -3f)));
        assertEquals(-1, AimD.pearson(List.of(-5f, -4f, -3f), List.of(3f, 2f, 1f)), 1e-12);
        assertEquals(0, AimD.pearson(List.of(-1f, -1f, -1f), List.of(3f, 2f, 1f)), 1e-12);
    }

    @Test
    void aimdComparesDistinctValuesWithThePreviousWindowAndCorrectsExcessKurtosis() {
        assertTrue(AimD.hasNormalGrowth(45, 30));
        assertFalse(AimD.hasNormalGrowth(45, 45));
        assertEquals(-1.2, AimD.correctedExcessKurtosis(-1.36, 4), 1e-12);
    }
}
