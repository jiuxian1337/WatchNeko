package cc.watchneko.checks.impl.packetorder;

import cc.watchneko.utils.latency.CompensatedOpenWindow;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PacketOrderPTest {
    @Test
    void detectsOnlyARepeatedClickOnTheSameClosedServerContainer() {
        var state = new PacketOrderP.CloseTickState();
        state.onTickEnd();
        state.onClose(7);
        state.onClick(8, true);
        state.onClick(7, false);
        assertNull(state.onTickEnd());

        state.onClose(7);
        state.onClick(7, true);
        assertEquals("clicked closed server container id=7", state.onTickEnd());
    }

    @Test
    void allowsThePlayerToReopenItsOwnInventoryWithoutAnOpenPacket() {
        var state = new PacketOrderP.CloseTickState();
        state.onTickEnd();
        state.onClose(CompensatedOpenWindow.PLAYER_INVENTORY);
        state.onClick(CompensatedOpenWindow.PLAYER_INVENTORY, true);
        assertNull(state.onTickEnd());
    }

    @Test
    void separatesTicks() {
        var state = new PacketOrderP.CloseTickState();
        state.onTickEnd();
        state.onClose(7);
        assertNull(state.onTickEnd());
        state.onClick(7, true);
        assertNull(state.onTickEnd());
    }

    @Test
    void dropsEvidenceWhenMovementPacketsSuggestMergedTicks() {
        var state = new PacketOrderP.CloseTickState();
        state.onTickEnd();
        state.onClose(7);
        state.onClick(7, true);
        state.onMovement();
        state.onMovement();
        assertNull(state.onTickEnd());

        state.onClose(7);
        state.onMovement();
        state.onClick(7, true);
        assertEquals("clicked closed server container id=7", state.onTickEnd());
    }

    @Test
    void waitsForANewBoundaryAfterAnUncertainTick() {
        var state = new PacketOrderP.CloseTickState();
        state.onTickEnd();
        state.onClose(7);
        state.onClick(7, true);
        state.invalidate();
        state.onClose(7);
        state.onClick(7, true);
        assertNull(state.onTickEnd());

        state.onClose(7);
        state.onClick(7, true);
        assertEquals("clicked closed server container id=7", state.onTickEnd());
    }

    @Test
    void cancelledTransactionDoesNotDiscardCloseEvidence() {
        var state = new PacketOrderP.CloseTickState();
        state.onTickEnd();
        state.onClose(7);
        state.onCancelled(PacketType.Play.Client.PONG);
        state.onClick(7, true);
        assertEquals("clicked closed server container id=7", state.onTickEnd());

        state.onClose(7);
        state.onCancelled(PacketType.Play.Client.CLOSE_WINDOW);
        state.onClick(7, true);
        assertNull(state.onTickEnd());
    }

    @Test
    void aServerCloseBetweenTicksIsNotAClientClose() {
        var windows = new CompensatedOpenWindow();
        var state = new PacketOrderP.CloseTickState();
        windows.confirm(windows.serverOpen(7, false));
        state.onTickEnd();

        windows.confirm(windows.serverClose());
        state.onClick(7, windows.mustBeClosed());
        assertNull(state.onTickEnd());
    }

    @Test
    void aServerCanReopenTheSameContainerIdInATick() {
        var windows = new CompensatedOpenWindow();
        var state = new PacketOrderP.CloseTickState();
        windows.confirm(windows.serverOpen(7, false));
        state.onTickEnd();
        windows.onClientClose(7);
        state.onClose(7);

        windows.mayHaveApplied(windows.serverOpen(7, false));
        windows.onContainerClick(7);
        state.onClick(7, windows.mustBeClosed());
        assertNull(state.onTickEnd());
    }

    @Test
    void ignoresInjectedClosesUntilEveryMitigationIsAcknowledged() {
        var state = new PacketOrderP.CloseTickState();
        state.onTickEnd();
        state.beginMitigation();
        state.beginMitigation();
        state.onClose(7);
        state.onClick(7, true);
        assertNull(state.onTickEnd());

        state.endMitigation();
        state.onTickEnd();
        state.onClose(7);
        state.onClick(7, true);
        assertNull(state.onTickEnd());

        state.endMitigation();
        state.onClose(7);
        state.onClick(7, true);
        assertNull(state.onTickEnd());
        state.onClose(7);
        state.onClick(7, true);
        assertEquals("clicked closed server container id=7", state.onTickEnd());
    }

    @Test
    void emitsOnlyTheFirstViolationInEachTick() {
        var state = new PacketOrderP.CloseTickState();
        state.onTickEnd();
        state.onClose(7);
        state.onClick(7, true);
        state.onClose(8);
        state.onClick(8, true);
        assertEquals("clicked closed server container id=7", state.onTickEnd());
        assertNull(state.onTickEnd());
    }
}
