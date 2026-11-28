package cc.watchneko.checks.impl.aim;

import cc.watchneko.checks.impl.aim.processor.AimProcessor;
import cc.watchneko.manager.CheckManager;
import cc.watchneko.manager.SetbackTeleportUtil;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.anticheat.update.RotationSequence;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.PacketStateData;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.data.packetentity.PacketEntitySelf;
import cc.watchneko.utils.latency.CompensatedEntities;
import cc.watchneko.utils.math.TrigHandler;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class AimTrajectorySamplerTest {
    @Test
    void samplesPacketYawAndDiagnosesAnUnmatchedCancelledAttack() throws ReflectiveOperationException {
        PacketEventsAPI<?> previousApi = PacketEvents.getAPI();
        PacketEventsAPI<?> api = mock(PacketEventsAPI.class);
        when(api.getSettings()).thenReturn(new PacketEventsSettings());
        when(api.getServerManager()).thenReturn(() -> ServerVersion.V_1_8_8);
        PacketEvents.setAPI(api);

        try (var logs = mockStatic(LogUtil.class)) {
            PlayerData player = createPlayer();
            double direction = Math.toRadians(120);
            double x = -2.5 * Math.sin(direction);
            double z = 2.5 * Math.cos(direction);
            PacketEntity target = new PacketEntity(player, EntityTypes.PLAYER);
            target.settlePosition(player, new SimpleCollisionBox(x, 0, z, x, 0, z));
            when(player.compensatedEntities.getEntity(2)).thenReturn(target);

            AimY aimY = mock(AimY.class);
            AimZ aimZ = mock(AimZ.class);
            when(aimY.settings()).thenReturn(new AimTrajectorySampler.Settings(true, true));
            when(aimZ.settings()).thenReturn(new AimTrajectorySampler.Settings(true, true));
            when(aimZ.isEnabled()).thenReturn(true);
            AimTrajectorySampler sampler = new AimTrajectorySampler(player, aimY, aimZ);
            PacketReceiveEvent movement = mock(PacketReceiveEvent.class);
            when(movement.getPacketType()).thenReturn(PacketType.Play.Client.PLAYER_ROTATION);
            PacketReceiveEvent attack = mock(PacketReceiveEvent.class);
            when(attack.getPacketType()).thenReturn(PacketType.Play.Client.INTERACT_ENTITY);

            sampler.onPacketReceive(movement);
            sampler.onPacketReceive(movement);
            logs.verify(() -> LogUtil.info("[AimY] Tester state=missing-punishment-group"));
            when(aimY.isEnabled()).thenReturn(true);
            observeAttack(player, sampler, attack);

            for (int i = 0; i < AimPeriodicity.WINDOW_TICKS; i++) {
                if (i == 48) observeAttack(player, sampler, attack);
                player.xRot = 120 + (i % 2) * 2;
                sampler.onPacketReceive(movement);
            }
            logs.verify(() -> LogUtil.info("[AimY] Tester state=sampling"));
            logs.verify(() -> LogUtil.info("[AimY] Tester baseline-noise samples=47/48"));

            observeAttack(player, sampler, attack);
            player.xRot = 138;
            for (int i = 0; i < 3; i++) sampler.onPacketReceive(movement);
            for (int i = 0; i < 6; i++) {
                player.xRot -= 3;
                sampler.onPacketReceive(movement);
            }
            when(attack.isCancelled()).thenReturn(true);
            observeAttack(player, sampler, attack);
            for (int i = 0; i < 4; i++) sampler.onPacketReceive(movement);
            logs.verify(() -> LogUtil.info(argThat(message -> message.startsWith("[AimZ] Tester attack-window")
                    && message.endsWith("last-accepted-offset=-9 last-cancelled-offset=0"))));
            logs.verify(() -> LogUtil.info(argThat(message -> message.startsWith("[AimY] Tester braking attack-window")
                    && message.endsWith("last-accepted-offset=-9 last-cancelled-offset=0"))));
        } finally {
            PacketEvents.setAPI(previousApi);
        }
    }

    private static PlayerData createPlayer() throws ReflectiveOperationException {
        PlayerData player = mock(PlayerData.class);
        when(player.getName()).thenReturn("Tester");
        when(player.getYaw()).thenCallRealMethod();
        when(player.getPitch()).thenCallRealMethod();
        when(player.getClientVersion()).thenReturn(ClientVersion.V_1_8);
        when(player.getEyeHeight()).thenReturn(1.62);
        when(player.getMovementThreshold()).thenReturn(0.0002);
        when(player.getWorldUID()).thenReturn(UUID.randomUUID());
        when(player.isExperimentalChecks()).thenReturn(true);
        SetbackTeleportUtil setback = mock(SetbackTeleportUtil.class);
        when(player.getSetbackTeleportUtil()).thenReturn(setback);
        player.gamemode = GameMode.SURVIVAL;
        player.entityID = 1;

        CheckManager checks = mock(CheckManager.class);
        AimProcessor aim = mock(AimProcessor.class);
        aim.modeY = 0.15;
        when(checks.getRotationCheck(AimProcessor.class)).thenReturn(aim);
        CompensatedEntities entities = mock(CompensatedEntities.class);
        entities.self = mock(PacketEntitySelf.class);
        when(entities.self.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE)).thenReturn(3.0);
        setPlayerField(player, "checkManager", checks);
        setPlayerField(player, "compensatedEntities", entities);
        setPlayerField(player, "rotationSequence", new RotationSequence());
        setPlayerField(player, "packetStateData", new PacketStateData());
        setPlayerField(player, "trigHandler", new TrigHandler(player));
        return player;
    }

    private static void setPlayerField(PlayerData player, String name, Object value) throws ReflectiveOperationException {
        Field field = PlayerData.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(player, value);
    }

    private static void observeAttack(PlayerData player, AimTrajectorySampler sampler, PacketReceiveEvent packet) {
        player.rotationSequence.onAttackObserved(2);
        sampler.onPacketReceive(packet);
    }
}
