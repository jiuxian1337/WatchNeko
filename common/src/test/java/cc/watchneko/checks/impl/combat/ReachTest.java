package cc.watchneko.checks.impl.combat;

import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.math.Vector3dm;
import com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Client;
import com.github.retrooper.packetevents.util.Vector3d;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReachTest {
    private static final Vector3dm FORWARD = new Vector3dm(0, 0, 1);
    private static final Vector3dm SIDEWAYS = new Vector3dm(1, 0, 0);

    @Test
    void transactionRepliesAndDuplicateMovementLeaveTheAttackPending() {
        assertFalse(Reach.finishesPendingAttacks(Client.PONG, false));
        assertFalse(Reach.finishesPendingAttacks(Client.WINDOW_CONFIRMATION, false));
        assertFalse(Reach.finishesPendingAttacks(Client.PLAYER_POSITION_AND_ROTATION, true));
        assertTrue(Reach.finishesPendingAttacks(Client.PLAYER_POSITION_AND_ROTATION, false));
        assertTrue(Reach.finishesPendingAttacks(Client.CLIENT_TICK_END, false));
    }

    @Test
    void checksTheBoxCapturedBeforeTheTargetMoves() {
        var boxAtAttack = new SimpleCollisionBox(-0.05, 0, 2.2, 0.85, 1.8, 2.8).expand(0.0302);
        var boxAfterInterpolation = new SimpleCollisionBox(0.05, 0, 2.2, 0.85, 1.8, 2.8).expand(0.0302);
        var pending = attack(boxAtAttack, new double[]{1.62});

        assertEquals(Reach.ResultType.NONE, pending.check(List.of(SIDEWAYS, FORWARD)).type());
        assertEquals(Reach.ResultType.HITBOX, attack(boxAfterInterpolation, new double[]{1.62}).check(List.of(FORWARD)).type());
    }

    @Test
    void keepsAttackEyeHeightsAcrossLaterAttributeUpdates() {
        double[] eyeHeights = {0.4};
        var pending = attack(new SimpleCollisionBox(-0.3, 0, 2.2, 0.3, 0.6, 2.8), eyeHeights);
        eyeHeights[0] = 1.62;

        assertEquals(Reach.ResultType.NONE, pending.check(List.of(FORWARD)).type());
    }

    @Test
    void immediateAndDeferredChecksUseTheSameRangeAndPadding() {
        var nearLimit = attack(new SimpleCollisionBox(-0.3, 0, 3.02, 0.3, 1.8, 3.62).expand(0.03), new double[]{1.62});
        assertFalse(nearLimit.isOutOfRange());
        assertEquals(Reach.ResultType.NONE, nearLimit.check(List.of(FORWARD)).type());
        assertEquals(Reach.ResultType.HITBOX, nearLimit.check(List.of(SIDEWAYS)).type());

        var beyondLimit = attack(new SimpleCollisionBox(-0.3, 0, 3.08, 0.3, 1.8, 3.68).expand(0.03), new double[]{1.62});
        assertTrue(beyondLimit.isOutOfRange());
        assertEquals(Reach.ResultType.REACH, beyondLimit.check(List.of(FORWARD)).type());
    }

    private static Reach.AttackSnapshot attack(SimpleCollisionBox box, double[] eyeHeights) {
        return new Reach.AttackSnapshot(null, new Vector3d(0, 0, 0), box, eyeHeights, 3);
    }
}
