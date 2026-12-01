package cc.watchneko.analysis;

import cc.watchneko.cloud.VerdictLabel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerdictVotesTest {
    @Test
    void overlapDoesNotGiveTenDenseWindowsFullRotationCoverage() {
        var dense = new VerdictVotes(10, 8, 0, 22);
        for (int anchor = 1; anchor <= 10; anchor++) {
            assertTrue(dense.add(VerdictLabel.CHEAT_LIKE, anchor, anchor));
        }
        assertFalse(dense.shouldFlag());
        assertFalse(dense.add(VerdictLabel.CHEAT_LIKE, 11, 10));
        dense.add(VerdictLabel.CHEAT_LIKE, 11, 11);
        assertFalse(dense.shouldFlag());
        dense.add(VerdictLabel.CHEAT_LIKE, 12, 12);
        assertTrue(dense.shouldFlag());

        var sparse = new VerdictVotes(10, 8, 0, 22);
        for (int anchor = 0; anchor < 10; anchor++) {
            sparse.add(VerdictLabel.CHEAT_LIKE, anchor * 50, anchor * 11);
        }
        assertTrue(sparse.shouldFlag());
    }

    @Test
    void expiresAttacksFromAnEarlierFight() {
        final var votes = new VerdictVotes(10, 8, 1_500);
        for (int attack = 0; attack < 10; attack++) {
            votes.add(VerdictLabel.CHEAT_LIKE, attack * 100L);
        }
        assertTrue(votes.shouldFlag());
        votes.clear();

        for (int attack = 0; attack < 5; attack++) {
            votes.add(VerdictLabel.CHEAT_LIKE, attack * 100L);
        }
        for (int attack = 0; attack < 5; attack++) {
            votes.add(VerdictLabel.CHEAT_LIKE, 2_000 + attack * 100L);
        }
        assertFalse(votes.shouldFlag());
        assertEquals(5, votes.cheatVotes());
        assertEquals(5, votes.size());
    }

    @Test
    void countsAnAttackAtTheExactAgeLimitAndTracksEviction() {
        final var votes = new VerdictVotes(3, 2, 100);
        votes.add(VerdictLabel.CHEAT_LIKE, 0);
        votes.add(VerdictLabel.CHEAT_LIKE, 40);
        votes.add(VerdictLabel.UNCERTAIN, 100);
        assertTrue(votes.shouldFlag());
        votes.add(VerdictLabel.LEGIT_LIKE, 101);
        assertFalse(votes.shouldFlag());
        assertEquals(1, votes.cheatVotes());
        votes.add(VerdictLabel.CHEAT_LIKE, 120);
        assertFalse(votes.shouldFlag());
        assertEquals(1, votes.cheatVotes());
    }
}
