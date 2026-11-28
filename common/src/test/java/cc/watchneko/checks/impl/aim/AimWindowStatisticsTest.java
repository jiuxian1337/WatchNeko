package cc.watchneko.checks.impl.aim;

import cc.watchneko.utils.anticheat.update.RotationUpdate;
import cc.watchneko.utils.data.HeadRotation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimWindowStatisticsTest {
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
