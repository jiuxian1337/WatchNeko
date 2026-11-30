package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.checks.impl.scaffolding.ScaffoldProcessor.Placement;
import com.github.retrooper.packetevents.util.Vector3i;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ScaffoldETest {
    @Test
    void mixedSneakDurationsDoNotLookLikeASequenceOfShortSneaks() {
        var bridge = new Bridge();
        for (int sample = 0; sample < 25; sample++) {
            assertNull(bridge.sneakAndPlace(sample % 3 == 0 ? 4 : 1, false));
        }
    }

    @Test
    void detectsOnlyWhenThePlacementHasAFullWindow() {
        var bridge = new Bridge();
        for (int sample = 0; sample < 24; sample++) {
            assertNull(bridge.sneakAndPlace(2, false));
        }
        ScaffoldE.Match match = bridge.sneakAndPlace(2, true);
        assertNotNull(match);
        assertEquals(2.0, match.average());
        assertEquals(0.0, match.deviation());
        assertNull(bridge.sneakAndPlace(2, false));
    }

    @Test
    void rejectsLongOrInconsistentSneaks() {
        var longSneaks = new Bridge();
        var inconsistentSneaks = new Bridge();
        for (int sample = 0; sample < 24; sample++) {
            assertNull(longSneaks.sneakAndPlace(4, false));
            assertNull(inconsistentSneaks.sneakAndPlace(1, false));
        }
        assertNull(longSneaks.sneakAndPlace(4, false));
        assertNull(inconsistentSneaks.sneakAndPlace(20, false));
    }

    @Test
    void aPlacementAfterAnIdleGapStartsAFreshWindow() {
        var bridge = new Bridge();
        for (int sample = 0; sample < 24; sample++) {
            assertNull(bridge.sneakAndPlace(2, false));
        }
        bridge.idle(80);
        for (int sample = 0; sample < 24; sample++) {
            assertNull(bridge.sneakAndPlace(2, false));
        }
        assertNotNull(bridge.sneakAndPlace(2, false));
    }

    @Test
    void shortSneaksBetweenSporadicPlacementsDoNotFillTheWindow() {
        var bridge = new Bridge();
        for (int sample = 0; sample < 125; sample++) {
            bridge.sneak(2);
            bridge.release();
            bridge.idle(5);
            if (sample % 5 == 0) {
                assertNull(bridge.confirm(bridge.request()));
            }
        }
    }

    @Test
    void oneSneakCannotSupplyMultiplePlacementsAndUnconfirmedRequestsDoNotCount() {
        var bridge = new Bridge();
        for (int sample = 0; sample < 24; sample++) {
            bridge.sneak(2);
            bridge.request();
            bridge.release();
            bridge.idle(5);
        }
        assertNull(bridge.sneakAndPlace(2, false));

        bridge.sneak(2);
        var first = bridge.request();
        var second = bridge.request();
        assertNull(bridge.confirm(first));
        bridge.release();
        assertNull(bridge.confirm(second));
        for (int sample = 0; sample < 24; sample++) {
            assertNull(bridge.sneakAndPlace(2, false));
        }
        assertNotNull(bridge.sneakAndPlace(2, false));
    }

    @Test
    void interruptedSneakDoesNotCompleteAConfirmedSample() {
        var bridge = new Bridge();
        for (int sample = 0; sample < 24; sample++) {
            assertNull(bridge.sneakAndPlace(2, false));
        }
        bridge.sneak(2);
        assertNull(bridge.confirm(bridge.request()));
        bridge.now += TimeUnit.MILLISECONDS.toNanos(200);
        assertNull(bridge.release());
        assertNull(bridge.sneakAndPlace(2, false));
    }

    private static final class Bridge {
        private final ScaffoldE.SneakPattern pattern = new ScaffoldE.SneakPattern();
        private final ScaffoldProcessor.Placements requests = new ScaffoldProcessor.Placements();
        private int block;
        private long now;

        ScaffoldE.Match sneakAndPlace(int ticks, boolean confirmBeforeRelease) {
            sneak(ticks);
            var request = request();
            if (confirmBeforeRelease) {
                assertNull(confirm(request));
                return release();
            }
            assertNull(release());
            return confirm(request);
        }

        void sneak(int ticks) {
            for (int tick = 0; tick < ticks; tick++) {
                now += TimeUnit.MILLISECONDS.toNanos(50);
                pattern.tick(now, true);
            }
        }

        ScaffoldE.Match release() {
            now += TimeUnit.MILLISECONDS.toNanos(50);
            return pattern.tick(now, false);
        }

        void idle(int ticks) {
            for (int tick = 0; tick < ticks; tick++) {
                assertNull(release());
            }
        }

        Placement request() {
            now += TimeUnit.MILLISECONDS.toNanos(1);
            Vector3i support = new Vector3i(block++, 70, 0);
            Placement request = new Placement(support, support.add(1, 0, 0), now, true, false, 0, pattern.sneakAtPlacement(now));
            requests.add(request);
            return request;
        }

        ScaffoldE.Match confirm(Placement request) {
            Placement confirmed = requests.confirm(request.support(), request.placed(), now);
            assertNotNull(confirmed);
            return pattern.confirm(confirmed);
        }
    }
}
