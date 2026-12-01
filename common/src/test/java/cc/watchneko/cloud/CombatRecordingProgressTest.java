package cc.watchneko.cloud;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CombatRecordingProgressTest {
    private static final long SECOND = 1_000_000_000L;
    private static final RecordingSession.Movement FLYING =
            new RecordingSession.Movement("PLAYER_FLYING", false, false, true, null, null, null, null, null);

    private static RecordingSession session(AtomicLong clock, long target) {
        return new RecordingSession("rs-test", UUID.randomUUID(), "Player", Label.LEGIT, 2, true, null,
                target, clock::get);
    }

    @Test
    void mergesOverlappingCombatWindowsAndRequiresAnObservation() {
        final AtomicLong clock = new AtomicLong();
        final RecordingSession session = session(clock, 0);
        session.recordAttack("first", 0, 1);
        session.recordAttack("first", 2 * SECOND, 2);
        assertEquals(2 * SECOND + 1, session.effectiveCombatNanos(10 * SECOND));
        session.recordMovement("first", 10 * SECOND, 0, null, FLYING);
        assertEquals(7 * SECOND, session.effectiveCombatNanos(10 * SECOND));
        session.recordAttack("first", 11 * SECOND, 3);
        session.recordMovement("first", 12 * SECOND, 0, null, FLYING);
        assertEquals(8 * SECOND + 1, session.effectiveCombatNanos(12 * SECOND));
    }

    @Test
    void segmentEndAndPauseStopTheEarlierCombatTail() {
        final AtomicLong clock = new AtomicLong();
        final RecordingSession session = session(clock, 0);
        session.recordAttack("first", 0, 1);
        session.recordSegmentEnd("first", 3 * SECOND);
        session.recordAttack("first", 4 * SECOND, 2);
        session.recordMovement("second", 10 * SECOND, 0, null, FLYING);
        assertEquals(3 * SECOND, session.effectiveCombatNanos(10 * SECOND));

        session.recordAttack("second", 11 * SECOND, 1);
        session.recordMovement("second", 12 * SECOND, 0, null, FLYING);
        clock.set(13 * SECOND);
        session.pause();
        session.recordAttack("second", 14 * SECOND, 2);
        assertEquals(4 * SECOND + 1, session.effectiveCombatNanos(18 * SECOND));
        session.resume();
        session.recordMovement("third", 20 * SECOND, 0, null, FLYING);
        assertEquals(4 * SECOND + 1, session.effectiveCombatNanos(20 * SECOND));
    }

    @Test
    void clipsUnknownLabelsButRetainsTheLatestAttackTailWithinTheSegment() {
        final AtomicLong clock = new AtomicLong();
        final RecordingSession session = session(clock, 0);
        session.recordAttack("first", 0, 1);
        clock.set(2 * SECOND);
        assertTrue(session.markLabel("unknown", null));
        session.recordAttack("first", 4 * SECOND, 2);
        assertEquals(2 * SECOND, session.effectiveCombatNanos(4 * SECOND));
        clock.set(5 * SECOND);
        assertTrue(session.markLabel("cheat", null));
        session.recordMovement("first", 8 * SECOND, 0, null, FLYING);
        assertEquals(5 * SECOND + 1, session.effectiveCombatNanos(8 * SECOND));
        session.recordMovement("first", 10 * SECOND, 0, null, FLYING);
        assertEquals(6 * SECOND, session.effectiveCombatNanos(10 * SECOND));
    }

    @Test
    void stopsAdmissionAtExactObservedTargetAndClipsTheSavedSegment() {
        final AtomicLong clock = new AtomicLong();
        final RecordingSession session = session(clock, 3 * SECOND);
        assertEquals(3 * SECOND, session.targetCombatNanos());
        session.recordAttack("first", 0, 1);
        assertFalse(session.closeIfCombatTargetReached(4 * SECOND));
        session.recordMovement("first", 4 * SECOND, 0, null, FLYING);
        assertEquals(1, session.size());
        assertEquals(3 * SECOND, session.effectiveCombatNanos(4 * SECOND));
        assertTrue(session.closeIfCombatTargetReached(4 * SECOND));
        assertFalse(session.closeIfCombatTargetReached(5 * SECOND));
        assertTrue(session.isClosed());
        assertEquals(3 * SECOND, session.replay().duration_nanos());
        assertEquals(3 * SECOND, session.replay().segment_ends().get("first").longValue());
    }

    @Test
    void reachingCapacityPreservesAValidPrefix() {
        final AtomicLong clock = new AtomicLong();
        final RecordingSession session = session(clock, 10 * SECOND);
        session.recordAttack("first", 0, 1);
        for (int index = 1; index < 400_000; index++) {
            session.recordMovement("first", 2 * SECOND, 0, null, FLYING);
        }
        session.recordAttack("first", 2 * SECOND, 2);
        assertEquals(400_000, session.size());
        assertEquals(0, session.droppedEvents());
        assertFalse(session.closeIfCombatTargetReached(3 * SECOND));
        assertTrue(session.closeIfCapacityReached(3 * SECOND));
        assertEquals(2 * SECOND, session.effectiveCombatNanos(3 * SECOND));
        assertEquals(2 * SECOND, session.replay().duration_nanos());
        assertEquals(2 * SECOND, session.replay().segment_ends().get("first").longValue());
    }

    @Test
    void cloudSampleRecordingCannotHaveAnAutomaticCombatTarget() {
        assertThrows(IllegalArgumentException.class, () -> new RecordingSession(
                "rs-test", UUID.randomUUID(), "Player", Label.LEGIT, 2, false, null, SECOND));
    }
}
