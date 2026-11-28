package cc.watchneko.checks.impl.badpackets;

import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.util.Vector3i;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BadPacketsUTest {
    @Test
    void acceptsPackedSwordBlockPosition() {
        final ServerVersion version = ServerVersion.V_1_8;
        // The vanilla 1.8 use-item position is (-1, -1, -1) packed into a long.
        final Vector3i usePosition = new Vector3i(-1L, version);
        assertTrue(BadPacketsU.isValidUsePosition(usePosition, version, ClientVersion.V_1_8));
    }

    @Test
    void acceptsPackedAirUsePositionFromUnsignedDecoder() {
        final Vector3i usePosition = new Vector3i(-1, 4095, -1);
        assertTrue(BadPacketsU.isValidUsePosition(usePosition, ServerVersion.V_1_8, ClientVersion.V_1_8));
    }

    @Test
    void acceptsUnsignedYOnPre18Packets() {
        assertTrue(BadPacketsU.isValidUsePosition(new Vector3i(-1, 255, -1), ServerVersion.V_1_7_10, ClientVersion.V_1_7_10));
    }

    @Test
    void acceptsPre18UsePositionAfterProtocolTranslation() {
        assertTrue(BadPacketsU.isValidUsePosition(new Vector3i(-1, 255, -1), ServerVersion.V_1_8, ClientVersion.V_1_7_10));
        assertTrue(BadPacketsU.isValidUsePosition(new Vector3i(-1, -1, -1), ServerVersion.V_1_8, ClientVersion.V_1_7_10));
    }

    @Test
    void rejectsPositionsThatDoNotMatchThePacketVersion() {
        assertFalse(BadPacketsU.isValidUsePosition(new Vector3i(-1, 255, -1), ServerVersion.V_1_8, ClientVersion.V_1_8));
        assertFalse(BadPacketsU.isValidUsePosition(new Vector3i(-1, -1, -1), ServerVersion.V_1_7_10, ClientVersion.V_1_7_10));
        assertFalse(BadPacketsU.isValidUsePosition(new Vector3i(0, -1, -1), ServerVersion.V_1_8, ClientVersion.V_1_8));
        assertFalse(BadPacketsU.isValidUsePosition(new Vector3i(-1, -1, 0), ServerVersion.V_1_8, ClientVersion.V_1_8));
    }
}
