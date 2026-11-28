package cc.watchneko.checks.impl.badpackets;

import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow.WindowClickType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BadPacketsPTest {
    @Test
    void acceptsAReboundMouseButtonWhenCloning() {
        assertFalse(BadPacketsP.invalidButton(WindowClickType.CLONE, 4));
        assertTrue(BadPacketsP.invalidButton(WindowClickType.CLONE, -1));
        assertTrue(BadPacketsP.invalidButton(WindowClickType.PICKUP, 4));
    }
}
