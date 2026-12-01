package cc.watchneko.cloud;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ReplayMatchesTest {
    private static final long SECOND = 1_000_000_000L;
    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();
    private final UUID carol = UUID.randomUUID();
    private final UUID dan = UUID.randomUUID();

    @AfterEach
    void clearMatches() {
        ReplayMatches.clear();
    }

    @Test
    void sharesTheIdInBothDirectionsAcrossLongGapsAndUnrelatedFights() {
        final String first = hit(alice, bob, 0);
        assertNotNull(first);
        assertEquals(first, hit(bob, alice, 60 * SECOND));
        assertNotEquals(first, hit(carol, dan, 120 * SECOND));
        assertEquals(first, hit(alice, bob, 600 * SECOND));
        assertEquals(first, hit(bob, alice, 600 * SECOND + 1));
    }

    @Test
    void changingOpponentsEndsBothEarlierMatches() {
        final String first = hit(alice, bob, 0);
        final String second = hit(carol, dan, SECOND);
        final String newPair = hit(alice, carol, SECOND + 1);
        assertNotEquals(first, newPair);
        assertNotEquals(second, newPair);

        final String remainingPair = hit(bob, dan, 3 * SECOND);
        assertNotEquals(first, remainingPair);
        assertNotEquals(second, remainingPair);
        assertNotEquals(newPair, remainingPair);
        assertEquals(newPair, hit(carol, alice, 4 * SECOND));

        final String reunitedPair = hit(alice, bob, 4 * SECOND + 1);
        assertNotEquals(first, reunitedPair);
        assertNotEquals(newPair, reunitedPair);
        assertEquals(reunitedPair, hit(bob, alice, 4 * SECOND + 2));
    }

    @Test
    void rejectsDelayedObservationsFromEitherSideOfAnOpponentChange() {
        hit(alice, bob, SECOND);
        final String current = hit(alice, carol, 3 * SECOND);

        assertNull(hit(bob, alice, 2 * SECOND));
        assertNull(hit(dan, alice, 2 * SECOND));
        assertNull(hit(bob, dan, 2 * SECOND));
        assertEquals(current, hit(carol, alice, 4 * SECOND));
    }

    @Test
    void clearingStateAllowsAFreshStart() {
        final String old = hit(alice, bob, 0);
        ReplayMatches.clear();
        assertNotEquals(old, hit(alice, bob, 0));
    }

    private static String hit(final UUID attacker, final UUID target, final long now) {
        return ReplayMatches.observe(attacker, RecordingSession.playerKey(target), now);
    }
}
