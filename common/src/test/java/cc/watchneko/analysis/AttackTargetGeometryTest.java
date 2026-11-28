package cc.watchneko.analysis;

import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.math.Vector3dm;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AttackTargetGeometryTest {
    @Test
    void measuresAlignmentToTheCenterAndRecordsPositionUncertainty() {
        final var positions = new SimpleCollisionBox(2, 1, 3, 4, 1, 5);
        final var hitbox = new SimpleCollisionBox(1.7, 1, 2.7, 4.3, 3, 5.3);
        final var aligned = AttackTargetGeometry.project(new Vector3dm(6, 0, 8), positions, hitbox, 0, 2, 0, 1);
        assertEquals(1, aligned.lookDot(), 1e-12);
        assertEquals(5, aligned.distance(), 1e-12);
        assertEquals(Math.sqrt(2), aligned.positionRadius(), 1e-12);
        assertEquals(0, aligned.axes().yaw().errorDegrees(), 1e-12);
        assertEquals(0, aligned.axes().pitch().marginDegrees(), 1e-12);

        final var opposite = AttackTargetGeometry.project(new Vector3dm(-6, 0, -8), positions, hitbox, 0, 2, 0, 1);
        assertEquals(-1, opposite.lookDot(), 1e-12);
        assertNull(AttackTargetGeometry.project(new Vector3dm(6, 0, 8), positions, hitbox, 3, 2, 4, 1));
    }

    @Test
    void measuresYawAcrossTheWrapAndUsesTheNearestPitchExtent() {
        final var feet = new SimpleCollisionBox(0.1, 0, -4, 0.1, 0, -4);
        final var hitbox = new SimpleCollisionBox(-1, 0, -5, 1, 2, -3);
        final double pitch = Math.toRadians(35);
        final var look = new Vector3dm(-0.01 * Math.cos(pitch), Math.sin(pitch), -Math.cos(pitch));
        final var measured = AttackTargetGeometry.project(look, feet, hitbox, 0, 0, 0, 1);

        final double expectedYaw = -Math.toDegrees(Math.atan2(0.1, 4) + Math.atan(0.01));
        assertEquals(expectedYaw, measured.axes().yaw().errorDegrees(), 1e-10);
        assertEquals(0, measured.axes().yaw().marginDegrees(), 1e-12);
        final double viewPitch = Math.atan2(look.getY(), Math.hypot(look.getX(), look.getZ()));
        assertEquals(Math.toDegrees(viewPitch - Math.atan2(2, 3)), measured.axes().pitch().marginDegrees(), 1e-10);
    }

    @Test
    void verticalLookKeepsPitchAndAnEnclosingBoxAllowsAllBearings() {
        final var feet = new SimpleCollisionBox(0.1, 1, 0, 0.1, 1, 0);
        final var hitbox = new SimpleCollisionBox(-0.2, 1, -0.3, 0.4, 3, 0.3);
        final var vertical = AttackTargetGeometry.project(new Vector3dm(0, 1, 0), feet, hitbox, 0, 0, 0, 1);
        assertNull(vertical.axes().yaw());
        assertEquals(0, vertical.axes().pitch().marginDegrees(), 1e-12);

        final var horizontal = AttackTargetGeometry.project(new Vector3dm(-1, 0, 0), feet, hitbox, 0, 0, 0, 1);
        assertEquals(360, horizontal.axes().yaw().spanDegrees(), 1e-12);
        assertEquals(0, horizontal.axes().yaw().marginDegrees(), 1e-12);
    }

    @Test
    void directionsThroughAContainedHitboxNeverMissItsProjectedAxes() {
        final var random = new Random(713);
        for (int count = 0; count < 1000; count++) {
            final double x = random.nextDouble(-6, 6);
            final double y = random.nextDouble(-3, 3);
            final double z = random.nextDouble(-6, 6);
            final double boxError = random.nextDouble(0, 0.6);
            final var feet = new SimpleCollisionBox(x - boxError, y - boxError, z - boxError,
                    x + boxError, y + boxError, z + boxError);
            final var hitbox = new SimpleCollisionBox(feet.minX - 0.3, feet.minY, feet.minZ - 0.3,
                    feet.maxX + 0.3, feet.maxY + 1.8, feet.maxZ + 0.3);
            final var look = new Vector3dm(x + random.nextDouble(-0.3, 0.3),
                    y + random.nextDouble(0, 1.8), z + random.nextDouble(-0.3, 0.3));
            final var result = AttackTargetGeometry.project(look, feet, hitbox, 0, 0, 0, 0.9);
            assertEquals(0, result.axes().yaw().marginDegrees(), 1e-10);
            assertEquals(0, result.axes().pitch().marginDegrees(), 1e-10);
        }
    }
}
