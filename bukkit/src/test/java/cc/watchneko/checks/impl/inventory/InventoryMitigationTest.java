package cc.watchneko.checks.impl.inventory;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.type.InventoryCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.latency.CompensatedOpenWindow;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InventoryMitigationTest {
    @Test
    void closedInventoryClickIsOnlyMitigatedAboveTheThresholdWithPermission() throws ReflectiveOperationException {
        PacketEventsAPI<?> previous = PacketEvents.getAPI();
        PacketEventsAPI<?> api = mock(PacketEventsAPI.class);
        when(api.getServerManager()).thenReturn(() -> ServerVersion.V_1_8_8);
        PacketEvents.setAPI(api);
        try {
            PlayerData player = mock(PlayerData.class);
            when(player.getClientVersion()).thenReturn(ClientVersion.V_1_8);
            setField(PlayerData.class, player, "openWindow", new CompensatedOpenWindow());
            InventoryF check = mock(InventoryF.class, CALLS_REAL_METHODS);
            setField(Check.class, check, "player", player);
            setField(Check.class, check, "setbackVL", 3.0);
            setField(InventoryCheck.class, check, "closeTransaction", Long.MAX_VALUE);
            check.setEnabled(true);
            doReturn(true).when(check).flagAndAlert();
            doNothing().when(check).closeInventory();

            PacketReceiveEvent click = mock(PacketReceiveEvent.class);
            when(click.getPacketType()).thenReturn(PacketType.Play.Client.CLICK_WINDOW);
            check.violations = 3;
            check.onPacketReceive(click);
            verify(check, never()).closeInventory();
            verify(click, never()).setCancelled(true);

            check.violations = 4;
            player.noModifyPacketPermission = true;
            check.onPacketReceive(click);
            verify(check, never()).closeInventory();
            verify(click, never()).setCancelled(true);

            player.noModifyPacketPermission = false;
            player.noSetbackPermission = true;
            check.onPacketReceive(click);
            verify(check, never()).closeInventory();
            verify(click, never()).setCancelled(true);

            player.noSetbackPermission = false;
            check.onPacketReceive(click);
            verify(check).closeInventory();
            verify(click).setCancelled(true);
        } finally {
            PacketEvents.setAPI(previous);
        }
    }

    private static void setField(Class<?> owner, Object instance, String name, Object value)
            throws ReflectiveOperationException {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(instance, value);
    }
}
