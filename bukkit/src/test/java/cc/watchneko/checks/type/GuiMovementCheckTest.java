package cc.watchneko.checks.type;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.impl.multiactions.MultiActionsC;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.data.KnownInput;
import cc.watchneko.utils.data.PacketStateData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GuiMovementCheckTest {
    private static final KnownInput FORWARD = new KnownInput(true, false, false, false, false, false, false);

    @Test
    void openingInventoryCanLeaveOneTickOfOldInput() throws ReflectiveOperationException {
        PacketStateData state = new PacketStateData();
        MultiActionsC check = check(state);
        var end = packet(PacketType.Play.Client.CLIENT_TICK_END);
        var click = packet(PacketType.Play.Client.CLICK_WINDOW);

        state.knownInput = FORWARD;
        check.onPacketReceive(end);
        check.onPacketReceive(click);
        check.onPacketReceive(end);
        state.knownInput = KnownInput.DEFAULT;
        check.onPacketReceive(end);

        verify(check, never()).flagAndAlert(anyString());
        verify(click, never()).setCancelled(anyBoolean());
    }

    @Test
    void sustainedHorizontalInputIsReportedOnlyAfterTwoEnds() throws ReflectiveOperationException {
        PacketStateData state = new PacketStateData();
        MultiActionsC check = check(state);
        var end = packet(PacketType.Play.Client.CLIENT_TICK_END);
        var click = packet(PacketType.Play.Client.CLICK_WINDOW);

        state.knownInput = FORWARD;
        check.onPacketReceive(end);
        check.onPacketReceive(click);
        check.onPacketReceive(end);
        verify(check, never()).flagAndAlert(anyString());

        check.onPacketReceive(end);
        verify(check).flagAndAlert("horizontal input persisted across GUI action");
        verify(click, never()).setCancelled(anyBoolean());
    }

    @Test
    void jumpAndOpposingKeysDoNotProveHorizontalInput() {
        assertFalse(new KnownInput(false, false, false, false, true, false, false).hasHorizontalInput());
        assertFalse(new KnownInput(true, true, true, true, false, false, false).hasHorizontalInput());
    }

    private static MultiActionsC check(PacketStateData state) throws ReflectiveOperationException {
        PlayerData player = mock(PlayerData.class);
        when(player.supportsEndTick()).thenReturn(true);
        setField(PlayerData.class, player, "packetStateData", state);
        MultiActionsC check = mock(MultiActionsC.class, CALLS_REAL_METHODS);
        setField(Check.class, check, "player", player);
        check.setEnabled(true);
        doReturn(true).when(check).flagAndAlert(anyString());
        return check;
    }

    private static PacketReceiveEvent packet(PacketTypeCommon type) {
        PacketReceiveEvent event = mock(PacketReceiveEvent.class);
        when(event.getPacketType()).thenReturn(type);
        return event;
    }

    private static void setField(Class<?> declaringClass, Object target, String fieldName, Object value)
            throws ReflectiveOperationException {
        var field = declaringClass.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
