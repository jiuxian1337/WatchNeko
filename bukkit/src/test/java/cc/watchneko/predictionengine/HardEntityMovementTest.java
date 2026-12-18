package cc.watchneko.predictionengine;

import cc.watchneko.checks.Check;
import cc.watchneko.events.packets.PacketWorldBorder;
import cc.watchneko.manager.CheckManager;
import cc.watchneko.manager.SetbackTeleportUtil;
import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementCollisionSolver.GroundContact;
import cc.watchneko.utils.anticheat.update.PositionUpdate;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.PacketStateData;
import cc.watchneko.utils.data.VectorData;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.data.packetentity.PacketEntityShulker;
import cc.watchneko.utils.enums.Pose;
import cc.watchneko.utils.latency.CompensatedEntities;
import cc.watchneko.utils.latency.CompensatedWorld;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.Collisions;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.util.LogManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HardEntityMovementTest {
    private static final double BOAT_TOP = 0.5625;
    private PacketEventsAPI<?> oldApi;
    private PlayerData player;
    private SetbackTeleportUtil setbacks;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        oldApi = PacketEvents.getAPI();
        PacketEventsAPI<?> api = mock(PacketEventsAPI.class);
        when(api.getServerManager()).thenReturn(() -> ServerVersion.V_1_21_6);
        when(api.getSettings()).thenReturn(new PacketEventsSettings());
        when(api.getLogManager()).thenReturn(mock(LogManager.class));
        PacketEvents.setAPI(api);

        player = mock(PlayerData.class);
        when(player.getClientVersion()).thenReturn(ClientVersion.V_1_21_6);
        when(player.getMaxUpStep()).thenReturn(0.6F);
        when(player.getMovementThreshold()).thenReturn(0.0002);
        player.pose = Pose.STANDING;
        player.clientVelocity = new Vector3dm();
        player.actualMovement = new Vector3dm();
        player.boundingBox = actorAt(0);

        var checks = mock(CheckManager.class);
        when(checks.getPacketCheck(PacketWorldBorder.class)).thenReturn(mock(PacketWorldBorder.class));
        setPlayerField("checkManager", checks);
        setPlayerField("lastTransactionSent", new AtomicInteger());
        setPlayerField("packetStateData", new PacketStateData());
        setPlayerField("movementSimulation", new MovementSimulation(true));
        setPlayerField("compensatedEntities", new CompensatedEntities(player));
        setPlayerField("compensatedWorld", new CompensatedWorld(player));
        setPlayerField("pointThreeEstimator", new PointThreeEstimator(player));
        setPlayerField("uncertaintyHandler", mock(UncertaintyHandler.class));
        setbacks = mock(SetbackTeleportUtil.class, CALLS_REAL_METHODS);
        var checkPlayer = Check.class.getDeclaredField("player");
        checkPlayer.setAccessible(true);
        checkPlayer.set(setbacks, player);
        when(player.getSetbackTeleportUtil()).thenReturn(setbacks);
    }

    @AfterEach
    void restorePacketEvents() {
        PacketEvents.setAPI(oldApi);
    }

    @Test
    void landingAndGroundProbeUseTheBoatTop() {
        spawn(1, EntityTypes.OAK_BOAT, 0.5, 0, 0.5);
        player.boundingBox = actorAt(0.62);

        assertEquals(BOAT_TOP - 0.62, collide(0, -0.08, 0).getY(), 1e-9);
        assertEquals(GroundContact.SUPPORTED, MovementCollisionSolver.groundNearPosition(player, 0.5, BOAT_TOP, 0.5));
        assertEquals(GroundContact.UNSUPPORTED, MovementCollisionSolver.groundNearPosition(player, 2.0, BOAT_TOP, 0.5));
    }

    @Test
    void legacyBoatHeightAndTranslatedBoatUncertaintyAreVersioned() {
        when(player.getClientVersion()).thenReturn(ClientVersion.V_1_8);
        when(PacketEvents.getAPI().getServerManager()).thenReturn(() -> ServerVersion.V_1_8_8);
        spawn(1, EntityTypes.BOAT, 0.5, 0, 0.5);
        player.boundingBox = actorAt(0.62);
        assertEquals((double) 0.6F - 0.62, collide(0, -0.08, 0).getY(), 1e-9);

        when(PacketEvents.getAPI().getServerManager()).thenReturn(() -> ServerVersion.V_1_21_6);
        spawn(2, EntityTypes.OAK_BOAT, 2.5, 0, 0.5);
        assertEquals(GroundContact.UNKNOWN,
                MovementCollisionSolver.groundNearPosition(player, 2.5, 0.6F + 6.0 / 32.0, 0.5));
    }

    @Test
    void overheadBoatEntersTheStepQueryFrom26_3() {
        spawn(1, EntityTypes.OAK_BOAT, 1.65, 0, 0.5);
        spawn(2, EntityTypes.OAK_BOAT, 1.65, 2.0, 0.5);
        player.lastOnGround = true;

        Vector3dm modern = collide(0.3, 0, 0);
        assertEquals(0.3, modern.getX(), 1e-9);
        assertEquals(BOAT_TOP, modern.getY(), 1e-9);

        when(player.getClientVersion()).thenReturn(ClientVersion.V_26_3);
        Vector3dm v26 = collide(0.3, 0, 0);
        assertEquals(0.1625, v26.getX(), 1e-9);
        assertEquals(0, v26.getY(), 1e-9);
    }

    @Test
    void happyGhastSideCollisionFollowsItsStillMetadata() {
        spawn(1, EntityTypes.HAPPY_GHAST, 3, 0, 0.5);

        assertEquals(0.4, collide(0.4, 0, 0).getX(), 1e-9);
        assertEquals(GroundContact.SUPPORTED, MovementCollisionSolver.groundNearPosition(player, 3, 4, 0.5));

        player.compensatedEntities.updateEntityMetadata(1, List.of(new EntityData<>(18, EntityDataTypes.BOOLEAN, true)));
        assertEquals(0.2, collide(0.4, 0, 0).getX(), 1e-9);
    }

    @Test
    void shulkerPeekUsesMetadataAndOpeningPushesTheActor() {
        var shulker = (PacketEntityShulker) spawn(1, EntityTypes.SHULKER, 0.5, 0, 0.5);
        assertEquals(GroundContact.SUPPORTED, MovementCollisionSolver.groundNearPosition(player, 0.5, 1, 0.5));
        assertEquals(GroundContact.UNSUPPORTED, MovementCollisionSolver.groundNearPosition(player, 0.5, 2, 0.5));

        player.compensatedEntities.updateEntityMetadata(1, List.of(
                new EntityData<>(17, EntityDataTypes.BYTE, (byte) 100),
                new EntityData<>(18, EntityDataTypes.BYTE, (byte) 0)));
        double opening = shulker.peekStep().next();
        assertTrue(opening > 0);
        player.boundingBox = actorAt(1);
        player.actualMovement.setY(opening);

        assertEquals(0, collide(0, -0.08, 0).getY(), 1e-9);
        assertEquals(opening, player.movementSimulation.candidateShove().getY(), 1e-9);

        shulker.tickPeek();
        shulker.setPeek((byte) 0);
        shulker.tickPeek();
        player.boundingBox = actorAt(1 + opening);
        assertEquals(-opening, collide(0, -0.08, 0).getY(), 1e-9);
        assertNull(player.movementSimulation.candidateShove());
    }

    @Test
    void pendingBoatMovementCannotAdvanceTheSetbackAnchor() {
        doReturn(false).when(setbacks).insideUnloadedChunk();
        var boat = spawn(1, EntityTypes.OAK_BOAT, 1.65, 0, 0.5);
        var frame = new PositionUpdate(new Vector3d(), new Vector3d(), false, null, null, false);
        setbacks.onPredictionComplete(new PredictionComplete(0, frame, true));
        var anchor = setbacks.lastKnownGoodPosition;
        var pending = new SimpleCollisionBox(0.2, 0, 0, 1.575, BOAT_TOP, 1.375);
        boat.sentMovement(pending);
        player.x = 1;
        player.movementSimulation.begin(player, frame, true);

        assertEquals(0.4, collide(0.4, 0, 0).getX(), 1e-9);
        assertFalse(player.movementSimulation.canJudgeMovement());
        assertNull(MovementCollisionSolver.setbackMovement(player, new Vector3dm(0.4, 0, 0)));
        setbacks.onPredictionComplete(new PredictionComplete(0, frame, false));
        assertSame(anchor, setbacks.lastKnownGoodPosition);
        player.movementSimulation.finishFrame();

        boat.receivedMovement(pending);
        player.movementSimulation.begin(player, frame, true);
        assertEquals(0.1625, collide(0.4, 0, 0).getX(), 1e-9);
        assertTrue(player.movementSimulation.canJudgeMovement());
        assertNotNull(MovementCollisionSolver.setbackMovement(player, new Vector3dm(0.4, 0, 0)));
        player.movementSimulation.finishFrame();
    }

    @Test
    void aSecondMovePreservesTheBoatInterpolationPositions() {
        var boat = spawn(1, EntityTypes.OAK_BOAT, 1.65, 0, 0.5);
        boat.onFirstTransaction(false, true, 1.85, 0, 0.5, player);
        boat.onSecondTransaction();
        for (int tick = 0; tick < 9; tick++) boat.onMovement(true);
        boat.onFirstTransaction(false, true, 1.85, 0, 0.5, player);
        boat.onSecondTransaction();

        var frame = new PositionUpdate(new Vector3d(), new Vector3d(), false, null, null, false);
        player.movementSimulation.begin(player, frame, true);
        player.actualMovement.setX(0.3425);
        assertEquals(0.3425, collide(0.4, 0, 0).getX(), 1e-9);
        assertTrue(player.movementSimulation.canJudgeMovement());
        assertNull(MovementCollisionSolver.setbackMovement(player, new Vector3dm(0.4, 0, 0)));
        player.movementSimulation.finishFrame();
    }

    @Test
    void pistonShoveStopsAtAHardEntity() {
        spawn(1, EntityTypes.OAK_BOAT, 2.4375, 0, 0.5);
        player.boundingBox = new SimpleCollisionBox(1.1, 0, 0.2, 1.7, 1.8, 0.8);
        BlockMotion motion = player.compensatedWorld.blockMotion;
        motion.blockAction(new Vector3i(0, 0, 0), StateTypes.PISTON, 0, BlockFace.EAST.getFaceValue());
        motion.endTick();

        assertEquals(0, collide(0, 0, 0).getX(), 1e-9);
        assertEquals(0.05, player.movementSimulation.candidateShove().getX(), 1e-9);
    }

    private PacketEntity spawn(int id, EntityType type, double x, double y, double z) {
        player.compensatedEntities.addEntity(id, UUID.randomUUID(), type, new Vector3d(x, y, z), 0, 0);
        return player.compensatedEntities.getEntity(id);
    }

    private Vector3dm collide(double x, double y, double z) {
        return Collisions.collide(player, x, y, z, y,
                new VectorData(new Vector3dm(x, y, z), VectorData.VectorType.Normal));
    }

    private static SimpleCollisionBox actorAt(double y) {
        return new SimpleCollisionBox(0.2, y, 0.2, 0.8, y + 1.8, 0.8);
    }

    private void setPlayerField(String name, Object value) throws ReflectiveOperationException {
        var field = PlayerData.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(player, value);
    }
}
