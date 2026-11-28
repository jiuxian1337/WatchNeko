package cc.watchneko.checks.impl.crash;

import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.nbt.NBTString;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExperimentalCrashLimitsTest {
    @Test
    void rateBudgetAbsorbsABurstButRefillsAtTheConfiguredRate() {
        var window = new ExperimentalCrashCheck.RateWindow(3);
        long second = TimeUnit.SECONDS.toNanos(1);
        assertFalse(window.overLimit(0, 4));
        assertFalse(window.overLimit(0, 2));
        assertTrue(window.overLimit(1, 1));
        assertFalse(window.overLimit(second, 3));
        assertTrue(window.overLimit(second + 1, 1));
        assertTrue(window.overLimit(10 * second, 7));
        assertFalse(window.overLimit(10 * second, 6));
    }

    @Test
    void bookEditsCanArriveTogetherAndStillRespectTheConfiguredAverageInterval() {
        long minimumInterval = TimeUnit.MILLISECONDS.toNanos(500);
        var edits = CrashJ.editRate(10, minimumInterval);
        for (int i = 0; i < 4; i++) assertFalse(edits.overLimit(0, 1));
        assertTrue(edits.overLimit(minimumInterval - 1, 1));
        assertFalse(edits.overLimit(minimumInterval, 1));
        assertTrue(edits.overLimit(minimumInterval, 1));
    }

    @Test
    void registrationRespectsChannelSyntaxAndBatchSize() {
        String registrations = "example:one" + (char) 0 + "example:two";
        assertEquals(CrashO.Registration.VALID, CrashO.registration(registrations.getBytes(StandardCharsets.UTF_8), false, 2));
        assertEquals(CrashO.Registration.OVER_BUDGET, CrashO.registration(registrations.getBytes(StandardCharsets.UTF_8), false, 1));
        assertEquals(CrashO.Registration.VALID,
                CrashO.registration((registrations + (char) 0).getBytes(StandardCharsets.UTF_8), false, 2));
        assertEquals(CrashO.Registration.MALFORMED,
                CrashO.registration((registrations + (char) 0 + "example").getBytes(StandardCharsets.UTF_8), false, 1));
        assertEquals(CrashO.Registration.VALID, CrashO.registration("Example".getBytes(StandardCharsets.UTF_8), true, 2));
        assertEquals(CrashO.Registration.VALID, CrashO.registration("BungeeCord".getBytes(StandardCharsets.UTF_8), false, 1));
        assertEquals(CrashO.Registration.VALID, CrashO.registration("bungeecord:main".getBytes(StandardCharsets.UTF_8), false, 1));
    }

    @Test
    void inventoryClickBoundsPreserveTheProtocolSentinels() {
        assertTrue(CrashS.validClickSlot(-999, 46));
        assertTrue(CrashS.validClickSlot(-1, 46));
        assertTrue(CrashS.validClickSlot(45, 46));
        assertFalse(CrashS.validClickSlot(46, 46));
        assertFalse(CrashS.validClickSlot(-2, -1));
        assertTrue(CrashS.validClickSlot(46, -1));
    }

    @Test
    void oldSignDefaultAcceptsTheProtocolsMultibyteLines() {
        String line = "汉".repeat(384);
        assertEquals(1152, ExperimentalCrashCheck.utf8Bytes(line));
        assertEquals(1152, CrashP.signLineBudget(384));
        assertEquals(256, CrashP.signLineBudget(256));
    }

    @Test
    void numericRecipeAdvertisementsAreTrackedOnNewerProtocols() {
        assertFalse(CrashQ.checksAdvertisement(ServerVersion.V_1_21));
        assertTrue(CrashQ.checksAdvertisement(ServerVersion.V_1_21_2));
        assertTrue(CrashQ.checksAdvertisement(ServerVersion.V_1_21_4));
        assertTrue(CrashQ.checksAdvertisement(ServerVersion.V_26_3));
    }

    @Test
    void decodedMetadataIsBoundedByDepthAndByTheSharedPacketBudget() {
        var child = new NBTCompound();
        child.setTag("name", new NBTString("ordinary item"));
        var tag = new NBTCompound();
        tag.setTag("metadata", child);

        var depthLimited = new CrashM.ItemBudget(new CrashM.Limits(8, 4, 8, 1, 128));
        assertFalse(depthLimited.acceptsNbt(tag, 0));

        var packetLimited = new CrashM.ItemBudget(new CrashM.Limits(8, 4, 5, 2, 128));
        assertTrue(packetLimited.acceptsNbt(tag, 0));
        assertFalse(packetLimited.acceptsNbt(tag, 0));
    }

    @Test
    void textBudgetMeasuresMultibyteCharactersAndChildComponents() {
        String text = "汉字🙂";
        var component = Component.text("a").append(Component.text(text));
        int bytes = 1 + text.getBytes(StandardCharsets.UTF_8).length;
        assertEquals(bytes, CrashItemText.size(component, bytes));
        assertTrue(CrashItemText.size(component, bytes - 1) > bytes - 1);
    }
}
