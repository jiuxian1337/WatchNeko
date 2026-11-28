package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.checks.impl.scaffolding.ScaffoldProcessor.Placement;
import com.github.retrooper.packetevents.util.Vector3i;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScaffoldFTest {
    @Test
    void scoresSustainedRapidPlacementsAlongTheSameBridge() {
        var chain = new ScaffoldF.Chain();
        for (int block = 0; block < 7; block++) {
            assertNull(place(chain, block, block + 1, block * 100L, true));
        }
        var match = place(chain, 7, 8, 700, true);
        assertNotNull(match);
        assertEquals(8, match.placements());
    }

    @Test
    void ignoresDisconnectedPlacementsNormalCadenceAndBunchedPackets() {
        var disconnected = new ScaffoldF.Chain();
        var walking = new ScaffoldF.Chain();
        var sneaking = new ScaffoldF.Chain();
        var batched = new ScaffoldF.Chain();
        for (int block = 0; block < 20; block++) {
            assertNull(place(disconnected, 2 * block, 2 * block + 1, block * 100L, true));
            assertNull(place(walking, block, block + 1, block * 220L, true));
            assertNull(place(sneaking, block, block + 1, block * 100L, false));
            assertNull(place(batched, block, block + 1, block * 2L, true));
        }
    }

    @Test
    void aBunchedPlacementCannotCompleteAPreviousChain() {
        var chain = new ScaffoldF.Chain();
        for (int block = 0; block < 7; block++) {
            assertNull(place(chain, block, block + 1, block * 100L, true));
        }
        assertNull(place(chain, 7, 8, 602, true));
        assertNull(place(chain, 8, 9, 702, true));
    }

    @Test
    void fillingTwoRowsBesideExistingGroundDoesNotFormAnOverGapChain() {
        var chain = new ScaffoldF.Chain();
        var pending = new ScaffoldProcessor.Placements();
        for (int block = 0; block < 30; block++) {
            int x = block / 2;
            int z = block % 2 == 0 ? 1 : 0;
            long time = TimeUnit.MILLISECONDS.toNanos(x * 250L + block % 2 * 100L);
            var placed = new Vector3i(x, 70, z);
            var support = block == 1 ? new Vector3i(0, 70, 1) : new Vector3i(x - 1, 70, z);
            boolean overGap = Placement.isOverGap(support, placed, pos -> pos.z != -1);
            pending.add(new Placement(support, placed, time, overGap, true, 0, null));
            var confirmed = pending.confirm(support, placed, time);
            if (confirmed == null) {
                chain.reset();
            } else {
                assertNull(chain.accept(confirmed));
            }
        }
    }

    @Test
    void overGapRequiresKnownAirBelowAndBesideTheNewBlock() {
        var support = new Vector3i(0, 70, 0);
        var placed = support.add(1, 0, 0);
        assertTrue(Placement.isOverGap(support, placed, pos -> !pos.equals(support)));
        assertFalse(Placement.isOverGap(support, placed, pos -> !pos.equals(placed.add(0, -1, 0))));
        assertFalse(Placement.isOverGap(support, placed, pos -> !pos.equals(placed.add(0, 0, 1))));
    }

    @Test
    void confirmsOnlyOneFreshRequestForTheExactCoordinates() {
        var pending = new ScaffoldProcessor.Placements();
        var support = new Vector3i(0, 70, 0);
        var placed = support.add(1, 0, 0);
        var request = new Placement(support, placed, TimeUnit.MILLISECONDS.toNanos(20), true, true, 0, null);
        pending.add(request);
        assertNull(pending.confirm(support, placed, TimeUnit.MILLISECONDS.toNanos(19)));
        assertNull(pending.confirm(support, support, TimeUnit.MILLISECONDS.toNanos(21)));
        assertEquals(request, pending.confirm(support, placed, TimeUnit.MILLISECONDS.toNanos(22)));
        assertNull(pending.confirm(support, placed, TimeUnit.MILLISECONDS.toNanos(23)));

        pending.add(request);
        pending.add(request);
        assertNull(pending.confirm(support, placed, TimeUnit.MILLISECONDS.toNanos(24)));
        assertNull(pending.confirm(support, placed, TimeUnit.MILLISECONDS.toNanos(25)));
        pending.add(request);
        assertNull(pending.confirm(support, placed, TimeUnit.MILLISECONDS.toNanos(771)));
    }

    @Test
    void supportedRetryCannotConfirmAnEarlierBridgeRequest() {
        var pending = new ScaffoldProcessor.Placements();
        var support = new Vector3i(0, 70, 0);
        var placed = support.add(1, 0, 0);
        pending.add(new Placement(support, placed, TimeUnit.MILLISECONDS.toNanos(20), true, true, 0, null));
        pending.add(new Placement(support, placed, TimeUnit.MILLISECONDS.toNanos(40), false, false, 0, null));

        assertNull(pending.confirm(support, placed, TimeUnit.MILLISECONDS.toNanos(50)));
        assertNull(pending.confirm(support, placed, TimeUnit.MILLISECONDS.toNanos(51)));
    }

    private static ScaffoldF.Match place(ScaffoldF.Chain chain, int support, int placed, long millis, boolean grounded) {
        return chain.accept(new Placement(new Vector3i(support, 70, 0), new Vector3i(placed, 70, 0),
                TimeUnit.MILLISECONDS.toNanos(millis), true, grounded, 28, null));
    }
}
