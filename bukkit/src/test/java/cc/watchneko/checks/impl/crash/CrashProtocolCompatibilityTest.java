package cc.watchneko.checks.impl.crash;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.netty.buffer.UnpooledByteBufAllocationHelper;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.nbt.NBTByte;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import com.github.retrooper.packetevents.util.LogManager;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEditBook;
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CrashProtocolCompatibilityTest {
    private PacketEventsAPI<?> previousApi;

    @BeforeEach
    void setUpPacketEvents() {
        previousApi = PacketEvents.getAPI();
        PacketEventsAPI<?> api = mock(PacketEventsAPI.class);
        LogManager logger = mock(LogManager.class);
        when(api.getSettings()).thenReturn(new PacketEventsSettings());
        when(api.getServerManager()).thenReturn(() -> ServerVersion.V_1_17);
        when(api.getNettyManager()).thenReturn(new NettyManagerImpl());
        when(api.getLogManager()).thenReturn(logger);
        PacketEvents.setAPI(api);
    }

    @AfterEach
    void restorePacketEvents() {
        PacketEvents.setAPI(previousApi);
    }

    @Test
    void ordinaryItemsCanCarryCustomResolvedMetadata() {
        var stone = ItemStack.builder().type(ItemTypes.STONE).amount(1).nbt("resolved", new NBTByte(true)).build();
        var budget = new CrashM.ItemBudget(new CrashM.Limits(512, 6, 8192, 48, 4096));
        assertTrue(budget.accepts(stone, false, 0));
    }

    @Test
    void legacyBookItemIsReadOn117ButTheFormatChangesOn1171() {
        ConfigManager config = mock(ConfigManager.class);
        when(config.getIntElse(anyString(), anyInt())).thenAnswer(call -> call.getArgument(1));
        CrashM check = mock(CrashM.class, CALLS_REAL_METHODS);
        check.onReload(config);

        var book = new WrapperPlayClientEditBook(0, List.of("A page"), null);
        book.setItemStack(ItemStack.builder().type(ItemTypes.WRITABLE_BOOK).amount(1).build());
        var legacy = bookEvent(ServerVersion.V_1_17, book);
        check.checkPacket(legacy);
        verify(legacy).setLastUsedWrapper(isA(WrapperPlayClientEditBook.class));

        var current = bookEvent(ServerVersion.V_1_17_1, book);
        check.checkPacket(current);
        verify(current, never()).setLastUsedWrapper(isA(WrapperPlayClientEditBook.class));
    }

    @Test
    void payloadLengthExcludesThePacketIdAndLeavesTheFrameReadable() {
        for (int packetId : new int[]{1, 130}) {
            Object frame = UnpooledByteBufAllocationHelper.buffer();
            try {
                ByteBufHelper.writeVarInt(frame, packetId);
                ByteBufHelper.writeByte(frame, 0);
                assertEquals(1, CrashN.payloadBytes(frame));
                assertEquals(packetId, ByteBufHelper.readVarInt(frame));
            } finally {
                ByteBufHelper.release(frame);
            }
        }
    }

    @Test
    void readsThePluginChannelWithoutConsumingTheEventsPayload() {
        Object buffer = UnpooledByteBufAllocationHelper.buffer();
        try {
            var writer = PacketWrapper.createUniversalPacketWrapper(buffer, ServerVersion.V_1_17);
            writer.writeString("minecraft:brand");
            writer.writeString("vanilla");
            PacketReceiveEvent event = mock(PacketReceiveEvent.class);
            when(event.getServerVersion()).thenReturn(ServerVersion.V_1_17);
            when(event.getByteBuf()).thenReturn(buffer);

            var message = InboundPluginMessage.read(event);
            assertNotNull(message);
            assertEquals("minecraft:brand", message.channel());
            assertEquals(8, message.size());
            assertEquals("minecraft:brand", writer.readString());
            assertEquals("vanilla", writer.readString());
        } finally {
            ByteBufHelper.release(buffer);
        }
    }

    @Test
    void softPolicyDropsDoNotRecordViolationsOrCountAsInvalidPackets() throws ReflectiveOperationException {
        var player = mock(PlayerData.class);
        when(player.getName()).thenReturn("Player");
        CrashL check = mock(CrashL.class, CALLS_REAL_METHODS);
        var playerField = Check.class.getDeclaredField("player");
        playerField.setAccessible(true);
        playerField.set(check, player);
        check.setEnabled(true);
        doReturn("CrashL").when(check).getCheckName();
        var window = new ExperimentalCrashCheck.RateWindow(1);
        var event = mock(PacketReceiveEvent.class);
        try (var log = mockStatic(LogUtil.class)) {
            long second = TimeUnit.SECONDS.toNanos(1);
            assertFalse(check.limit(event, window, 0, 2, "rate"));
            assertTrue(check.limit(event, window, 1, 1, "rate"));
            assertTrue(check.limit(event, window, 2, 1, "rate"));
            log.verify(() -> LogUtil.info("CrashL limited a packet for Player (rate)"));
            assertTrue(check.limit(event, window, second + 1, 2, "rate"));
            log.verify(() -> LogUtil.info("CrashL limited a packet for Player (rate)"), times(2));
            player.noModifyPacketPermission = true;
            assertFalse(check.limit(event, window, 2 * second + 1, 2, "rate"));
            assertFalse(check.limit(event, window, 2 * second + 2, 1, "rate"));
            log.verify(() -> LogUtil.info("CrashL would limit a packet for Player (rate)"));
        }
        verify(event, times(3)).setCancelled(true);
        verify(check, never()).flagAndAlert(anyString());
        verify(player, never()).onPacketCancel();
    }

    private static PacketReceiveEvent bookEvent(ServerVersion version, WrapperPlayClientEditBook book) {
        User user = mock(User.class);
        when(user.getClientVersion()).thenReturn(version.toClientVersion());
        PacketReceiveEvent event = mock(PacketReceiveEvent.class);
        when(event.getUser()).thenReturn(user);
        when(event.getPacketType()).thenReturn(PacketType.Play.Client.EDIT_BOOK);
        when(event.getServerVersion()).thenReturn(version);
        doReturn(book).when(event).getLastUsedWrapper();
        return event;
    }
}
