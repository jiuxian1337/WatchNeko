package cc.watchneko.checks.impl.packetorder;

import com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Client;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PacketOrderOTest {
    @Test
    void onlyWorldInputCarriesOrderingEvidence() {
        assertFalse(PacketOrderO.isOrderedInput(Client.PONG));
        assertFalse(PacketOrderO.isOrderedInput(Client.TELEPORT_CONFIRM));
        assertFalse(PacketOrderO.isOrderedInput(Client.CLICK_WINDOW));
        assertTrue(PacketOrderO.isOrderedInput(Client.ATTACK));
        assertTrue(PacketOrderO.isOrderedInput(Client.PICK_ITEM_FROM_BLOCK));
    }
}
