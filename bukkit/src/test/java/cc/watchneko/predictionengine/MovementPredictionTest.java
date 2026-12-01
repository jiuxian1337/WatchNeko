package cc.watchneko.predictionengine;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.WatchNekoAPI;
import cc.watchneko.checks.impl.groundspoof.NoFallB;
import cc.watchneko.checks.impl.prediction.OffsetHandler;
import cc.watchneko.manager.config.BaseConfigManager;
import cc.watchneko.platform.api.PlatformLoader;
import cc.watchneko.platform.api.manager.PermissionRegistrationManager;
import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.predictions.rideable.PredictionEngineBoat;
import cc.watchneko.utils.anticheat.update.PositionUpdate;
import cc.watchneko.utils.anticheat.update.PredictionComplete;
import cc.watchneko.utils.chunks.Column;
import cc.watchneko.utils.data.KnownInput;
import cc.watchneko.utils.data.VectorData;
import cc.watchneko.utils.data.VelocityData;
import cc.watchneko.utils.enums.BoatEntityStatus;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.GetBoundingBox;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.dimension.DimensionTypes;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import com.github.retrooper.packetevents.util.LogManager;
import com.github.retrooper.packetevents.util.Vector3d;
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MovementPredictionTest {
    private static final double FLOOR_Y = 65;
    private static final double LOWER_FLOOR_Y = FLOOR_Y - 2;
    private static final double FIRST_FALL = -0.08 * 0.98F;
    private static final float GROUND_FRICTION = 0.6F * 0.91F;
    private PacketEventsAPI<?> previousApi;
    private BaseConfigManager previousConfig;
    private Object previousLoader;
    private PlayerData player;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        previousApi = PacketEvents.getAPI();
        PacketEventsAPI<?> api = mock(PacketEventsAPI.class);
        when(api.getServerManager()).thenReturn(() -> ServerVersion.V_26_3);
        when(api.getSettings()).thenReturn(new PacketEventsSettings());
        when(api.getLogManager()).thenReturn(mock(LogManager.class));
        when(api.getNettyManager()).thenReturn(new NettyManagerImpl());
        PacketEvents.setAPI(api);

        Field loaderField = apiField("loader");
        previousLoader = loaderField.get(WatchNekoAPI.INSTANCE);
        var loader = mock(PlatformLoader.class);
        when(loader.getPermissionManager()).thenReturn(mock(PermissionRegistrationManager.class));
        loaderField.set(WatchNekoAPI.INSTANCE, loader);

        previousConfig = WatchNekoAPI.INSTANCE.getConfigManager();
        ConfigManager config = mock(ConfigManager.class, invocation -> {
            if (invocation.getMethod().getName().endsWith("Else")) return invocation.getArgument(1);
            return RETURNS_DEFAULTS.answer(invocation);
        });
        var configManager = new BaseConfigManager();
        configManager.load(config);
        apiField("configManager").set(WatchNekoAPI.INSTANCE, configManager);
    }

    @AfterEach
    void tearDown() throws ReflectiveOperationException {
        PacketEvents.setAPI(previousApi);
        apiField("configManager").set(WatchNekoAPI.INSTANCE, previousConfig);
        apiField("loader").set(WatchNekoAPI.INSTANCE, previousLoader);
    }

    private void init(ClientVersion version, double x) {
        var user = mock(User.class);
        when(user.getClientVersion()).thenReturn(version);
        when(user.getUUID()).thenReturn(UUID.randomUUID());
        player = new PlayerData(user);
        player.gamemode = GameMode.SURVIVAL;
        player.bukkitPlayer = mock(Player.class);
        player.dimensionType = DimensionTypes.OVERWORLD;
        player.getSetbackTeleportUtil().hasAcceptedSpawnTeleport = true;
        player.compensatedWorld.addToCache(new Column(0, 0, new BaseChunk[16], 0), 0, 0);
        player.compensatedWorld.updateBlock(0, 64, 0, WrappedBlockState.getDefaultState(StateTypes.STONE).getGlobalId());
        player.x = x;
        player.y = FLOOR_Y;
        player.z = 0.5;
        player.boundingBox = GetBoundingBox.getPlayerBoundingBox(player, player.x, player.y, player.z);
        player.onGround = player.lastOnGround = true;
        player.clientVelocity.setY(FIRST_FALL);
        player.packetStateData.didLastMovementIncludePosition = true;
        player.packetStateData.packetPlayerOnGround = true;
    }

    @Test
    void aReportedMoveKeepsGroundContactForTheTickItLeavesTheEdge() {
        init(ClientVersion.V_26_3, 1.25);
        player.packetStateData.knownInput = new KnownInput(false, false, true, false, false, false, false);
        double movementInput = 0.98F * 0.1F;
        assertMatchesMovement(moveTo(player.x + movementInput, FLOOR_Y, true), true);
        assertMatchesMovement(moveTo(player.x + movementInput * (1 + (double) GROUND_FRICTION), FLOOR_Y + FIRST_FALL, false), false);
    }

    @ParameterizedTest
    @EnumSource(value = ClientVersion.class, names = {"V_1_8", "V_1_17_1", "V_1_21_4", "V_26_3"})
    void walkingOffATwoBlockLedgeMatchesTheFallLandingAndNextSteps(ClientVersion version) {
        assertWalkOffTwoBlockLedge(version, false);
    }

    @Test
    void aLegacyClientWalksOffATwoBlockLedgeWithOneSnowLayer() {
        assertWalkOffTwoBlockLedge(ClientVersion.V_1_8, true);
    }

    private void assertWalkOffTwoBlockLedge(ClientVersion version, boolean snow) {
        init(version, 1.25);
        player.packetStateData.knownInput = new KnownInput(false, false, true, false, false, false, false);
        addTwoBlockLedge(snow);

        double x = player.x;
        double y = FLOOR_Y;
        double velocityX = 0;
        double velocityY = FIRST_FALL;
        boolean onGround = true;
        for (int tick = 0; tick < 12; tick++) {
            float friction = onGround ? GROUND_FRICTION : 0.91F;
            velocityX += 0.98F * (onGround ? 0.1F : 0.02F);
            double supportY = x - 0.6F / 2 < 1 ? FLOOR_Y : LOWER_FLOOR_Y;
            double movementY = Math.max(supportY - y, velocityY);
            onGround = movementY != velocityY;
            x += velocityX;
            y += movementY;

            assertMatchesMovement(moveTo(x, y, onGround), onGround);

            velocityX *= friction;
            velocityY = ((onGround ? 0 : velocityY) - 0.08) * 0.98F;
        }
        assertEquals(LOWER_FLOOR_Y, y);
    }

    @Test
    void aLegacyClientCanTurnAfterAnUnreportedMoveOffTheSnowyLedge() {
        init(ClientVersion.V_1_8, 1.28);
        addTwoBlockLedge(true);
        player.clientVelocity.setX(0.029);
        player.packetStateData.didLastMovementIncludePosition = false;
        player.uncertaintyHandler.lastPointThree.reset();
        player.movementCheckRunner.finishClientTick();

        // Vanilla 1.8.9 first moved to X=1.309 without reporting its position, then moved along Z.
        double[][] positions = {
                {1.324834001839161, 64.92159999847412, 0.5979999899864197},
                {1.3334793678475247, 64.76636799395752, 0.6711079909665578},
                {1.3413466511418697, 64.53584062504456, 0.7572362740082752},
                {1.3485058791460511, 64.23152379758702, 0.8552130140675003},
                {1.3550207768176146, 63.85489329934836, 0.9639718503233956},
                {1.3609493338695973, 63.40739540236494, 1.0825423944010324},
                {1.366344320942384, 63.0, 1.2100415928537762},
                {1.366344320942384, 63.0, 1.4240658567759923}
        };
        for (double[] position : positions) {
            boolean onGround = position[1] == LOWER_FLOOR_Y;
            assertMatchesMovement(moveTo(position[0], position[1], position[2], onGround), onGround);
        }
    }

    private void addTwoBlockLedge(boolean snow) {
        int stone = WrappedBlockState.getDefaultState(StateTypes.STONE).getGlobalId();
        player.compensatedWorld.updateBlock(0, (int) LOWER_FLOOR_Y, 0, stone);
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) {
                player.compensatedWorld.updateBlock(x, (int) LOWER_FLOOR_Y - 1, z, stone);
            }
        }
        if (snow) {
            var layer = WrappedBlockState.getDefaultState(StateTypes.SNOW);
            assertEquals(1, layer.getLayers());
            player.compensatedWorld.updateBlock(0, (int) FLOOR_Y, 0, layer.getGlobalId());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fallingAfterUnreportedMovementMatchesPositionAndGroundStatus(boolean sentTickWithoutPosition) {
        init(ClientVersion.V_1_17_1, 1.29);
        double unreportedX = 0.012;
        player.clientVelocity.setX(unreportedX);
        if (sentTickWithoutPosition) {
            player.packetStateData.didLastMovementIncludePosition = false;
            player.movementCheckRunner.finishClientTick();
        }

        double firstFallX = unreportedX * GROUND_FRICTION;
        assertMatchesMovement(moveTo(player.x + unreportedX + firstFallX, FLOOR_Y + FIRST_FALL, false), false);
        assertMatchesMovement(moveTo(player.x + firstFallX * GROUND_FRICTION, player.y + (FIRST_FALL - 0.08) * 0.98F, false), false);
    }

    @Test
    void theCurrentMoveCannotClearTheEdgeBeforeItsOwnVerticalCollision() {
        init(ClientVersion.V_1_17_1, 1.25);
        player.clientVelocity.setX(0.012);
        player.packetStateData.didLastMovementIncludePosition = false;
        player.movementCheckRunner.finishClientTick();

        var result = moveTo(1.36, FLOOR_Y + FIRST_FALL, false);

        assertTrue(result.onGround());
        assertEquals(0, result.displacement().y, 1.0E-6);
        assertTrue(player.checkManager.getNoFall().flipPlayerGroundStatus);
        assertTrue(offsetHandler().doesOffsetFlag(Math.abs(result.displacement().y - player.actualMovement.getY())));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBlockedMoveDoesNotAdvanceTheSetbackAnchor(boolean unloadedChunk) {
        init(ClientVersion.V_26_3, 0.5);
        assertMatchesMovement(moveTo(0.5, FLOOR_Y, true), true);
        var setbacks = player.getSetbackTeleportUtil();
        var anchor = setbacks.lastKnownGoodPosition;

        if (!unloadedChunk) setbacks.blockOffsets = true;
        var result = moveTo(unloadedChunk ? 16.5 : 0.51, FLOOR_Y, false);

        assertFalse(result.checked());
        assertFalse(player.checkManager.getNoFall().flipPlayerGroundStatus);
        assertSame(anchor, setbacks.lastKnownGoodPosition);
    }

    @Test
    void anUncheckedPredictionDoesNotScoreExplosionVelocity() {
        init(ClientVersion.V_26_3, 0.5);
        var explosion = new VelocityData(-1, 1, false, new Vector3dm(0, 0.4, 0));
        player.likelyExplosions = explosion;

        player.checkManager.getExplosionHandler().onPredictionComplete(prediction(false));

        assertEquals(0, explosion.offset);
    }

    @Test
    void movementCanBeCheckedBeforeTheBukkitPlayerIsAvailable() {
        init(ClientVersion.V_26_3, 0.5);
        player.bukkitPlayer = null;
        player.checkManager.getPostPredictionCheck(NoFallB.class).setEnabled(true);

        assertMatchesMovement(moveTo(0.5, FLOOR_Y, true), true);
    }

    @Test
    void fallDistanceIsOnlyComparedAcrossCheckedPredictions() {
        init(ClientVersion.V_26_3, 0.5);
        var check = player.checkManager.getPostPredictionCheck(NoFallB.class);
        check.setEnabled(true);
        player.onGround = player.lastOnGround = false;
        when(player.bukkitPlayer.getFallDistance()).thenReturn(5.0F, 0.0F);

        check.onPredictionComplete(prediction(true));
        check.onPredictionComplete(prediction(false));
        check.onPredictionComplete(prediction(true));

        verify(player.bukkitPlayer, never()).setFallDistance(anyFloat());
        assertFalse(player.checkManager.getNoFall().flipPlayerGroundStatus);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void noFallUsesTheTeleportSettingOnTheFirstMovementAfterTeleport(boolean ignoreTeleport) {
        init(ClientVersion.V_26_3, 0.5);
        var check = player.checkManager.getPostPredictionCheck(NoFallB.class);
        check.setEnabled(true);
        ConfigManager config = mock(ConfigManager.class);
        when(config.getBooleanElse("NoFallB.ignore-teleport", false)).thenReturn(ignoreTeleport);
        check.onReload(config);
        player.onGround = player.lastOnGround = false;
        when(player.bukkitPlayer.getFallDistance()).thenReturn(5.0F, 0.0F);

        check.onPredictionComplete(prediction(true));
        player.uncertaintyHandler.lastTeleportTicks.reset();
        check.onPredictionComplete(prediction(true));

        verify(player.bukkitPlayer, times(ignoreTeleport ? 0 : 1)).setFallDistance(5.0F);
        assertFalse(player.checkManager.getNoFall().flipPlayerGroundStatus);
    }

    @Test
    void boatInputsKeepTheTwoStuckSpeedCandidatesIndependent() {
        init(ClientVersion.V_26_3, 0.5);
        player.vehicleData.vehicleForward = 1.0F;
        player.setForceStuckSpeed(false);
        player.stuckSpeedMultiplier = new Vector3dm(0.25, 1, 0.25);
        var start = new VectorData(new Vector3dm(0, 0, 0.2), VectorData.VectorType.Knockback);

        var engine = new PredictionEngineBoat(player);
        var candidates = engine.applyInputsToVelocityPossibilities(player, Set.of(start), 0.1F);

        assertEquals(2, candidates.size());
        assertNotSame(candidates.get(0).vector, candidates.get(1).vector);
        assertEquals(0.2, start.vector.getZ());
        assertEquals((0.2 + 0.04F) * 0.25, candidates.get(0).vector.getZ(), 1.0E-9);
        assertEquals(0.2 + 0.04F, candidates.get(1).vector.getZ(), 1.0E-9);
        assertTrue(candidates.stream().allMatch(VectorData::isKnockback));
    }

    @Test
    void enteringWaterResetsTheVerticalVelocityOfEveryBoatCandidate() {
        init(ClientVersion.V_26_3, 0.5);
        var engine = new PredictionEngineBoat(player);
        player.lastX = player.x;
        player.lastY = player.y;
        player.lastZ = player.z;
        player.vehicleData.oldStatus = BoatEntityStatus.IN_AIR;
        player.vehicleData.status = BoatEntityStatus.IN_WATER;
        player.likelyKB = new VelocityData(1, 1, false, new Vector3dm(0.1, -0.3, 0));

        var candidates = engine.fetchPossibleStartTickVectors(player);

        assertEquals(2, candidates.size());
        for (VectorData candidate : candidates) {
            assertEquals(0, candidate.vector.getY());
        }
    }

    private PredictionComplete prediction(boolean checked) {
        var position = new Vector3d(player.x, player.y, player.z);
        return new PredictionComplete(0, new PositionUpdate(position, position, false, null, null, false), checked);
    }

    private MovementSimulation.Result moveTo(double x, double y, boolean onGround) {
        return moveTo(x, y, player.z, onGround);
    }

    private MovementSimulation.Result moveTo(double x, double y, double z, boolean onGround) {
        var from = new Vector3d(player.x, player.y, player.z);
        player.lastX = player.x;
        player.lastY = player.y;
        player.lastZ = player.z;
        player.x = x;
        player.y = y;
        player.z = z;
        player.packetStateData.packetPlayerOnGround = onGround;
        player.movementCheckRunner.processAndCheckMovementPacket(new PositionUpdate(from, new Vector3d(x, y, z), onGround, null, null, false));
        var result = player.movementSimulation.lastResult();
        player.packetStateData.didLastMovementIncludePosition = true;
        player.movementCheckRunner.finishClientTick();
        return result;
    }

    private void assertMatchesMovement(MovementSimulation.Result result, boolean onGround) {
        assertTrue(result.checked());
        assertEquals(onGround, result.onGround());
        assertFalse(player.checkManager.getNoFall().flipPlayerGroundStatus);
        var actual = new Vector3d(player.actualMovement.getX(), player.actualMovement.getY(), player.actualMovement.getZ());
        assertEquals(0, result.displacement().distance(actual), 1.0E-6);
    }

    private OffsetHandler offsetHandler() {
        return player.checkManager.getPostPredictionCheck(OffsetHandler.class);
    }

    private static Field apiField(String name) throws ReflectiveOperationException {
        Field field = WatchNekoAPI.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
