package cc.watchneko.checks.impl.scaffolding;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.type.ScaffoldCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.update.BlockPlace;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import com.github.retrooper.packetevents.util.Vector3i;
import org.junit.jupiter.api.Test;

import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScaffoldCancellationTest {
    @Test
    void cancelsOnlyTheTriggeringPlayersPlacementsUntilTheirTeleport() throws ReflectiveOperationException {
        PacketEventsAPI<?> previous = PacketEvents.getAPI();
        PacketEventsAPI<?> api = mock(PacketEventsAPI.class);
        when(api.getSettings()).thenReturn(new PacketEventsSettings());
        when(api.getServerManager()).thenReturn(() -> ServerVersion.V_1_8_8);
        PacketEvents.setAPI(api);
        try {
            assertEquals(ScaffoldD.outsideDiagonal(-45), ScaffoldD.outsideDiagonal(45));
            assertFalse(ScaffoldD.outsideDiagonal(-45));
            assertTrue(ScaffoldD.outsideDiagonal(-90));

            PlayerData first = mock(PlayerData.class);
            PlayerData second = mock(PlayerData.class);
            first.y = second.y = 70;
            ScaffoldProcessor triggering = processor(first);
            ScaffoldProcessor other = processor(second);
            ScaffoldCheck source = mock(ScaffoldCheck.class);
            when(source.shouldModifyPackets()).thenReturn(true);

            triggering.cancelPlacements(source, 1000);
            var allowed = placement();
            other.onBlockPlace(allowed);
            assertFalse(allowed.isCancelled());
            var cancelled = placement();
            triggering.onBlockPlace(cancelled);
            assertTrue(cancelled.isCancelled());

            first.lastServerTeleport++;
            var afterTeleport = placement();
            triggering.onBlockPlace(afterTeleport);
            assertFalse(afterTeleport.isCancelled());
        } finally {
            PacketEvents.setAPI(previous);
        }
    }

    private static ScaffoldProcessor processor(PlayerData player) throws ReflectiveOperationException {
        ScaffoldProcessor check = mock(ScaffoldProcessor.class, CALLS_REAL_METHODS);
        setField(Check.class, check, "player", player);
        setField(ScaffoldProcessor.class, check, "placementCancellations", new HashMap<>());
        return check;
    }

    private static BlockPlace placement() throws ReflectiveOperationException {
        BlockPlace result = mock(BlockPlace.class, CALLS_REAL_METHODS);
        setField(BlockPlace.class, result, "isBlock", true);
        result.position = new Vector3i(0, 69, 0);
        return result;
    }

    private static void setField(Class<?> owner, Object target, String name, Object value) throws ReflectiveOperationException {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
