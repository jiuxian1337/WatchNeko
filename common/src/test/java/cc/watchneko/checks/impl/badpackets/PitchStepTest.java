package cc.watchneko.checks.impl.badpackets;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PitchStepTest {
    @Test
    void nativeStepsThroughZeroAndAtThePitchClampAreValid() {
        assertFalse(BadPacketsZ.isSubStep(0.15000004f, -0.14999998f, 0.15));
        assertFalse(BadPacketsZ.isSubStep(89.9995f, 90f, 0.15));
        assertFalse(BadPacketsZ.isSubStep(10, Math.nextUp(10f), 0.15));
        assertTrue(BadPacketsZ.isSubStep(12, 12.0005f, 0.15));
    }
}
