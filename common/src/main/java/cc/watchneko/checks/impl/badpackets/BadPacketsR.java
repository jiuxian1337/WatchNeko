package cc.watchneko.checks.impl.badpackets;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;

import java.util.concurrent.TimeUnit;

@CheckData(name = "BadPacketsR", decay = 0.25, experimental = true)
public class BadPacketsR extends Check implements PacketCheck {
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2);
    private int positions = 0;
    private long clock = 0;
    private long lastTransTime;
    private int oldTransId = 0;
    private boolean observedWindow;
    private long lastTeleport;
    private int ticks;

    public BadPacketsR(final PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        boolean canObserve = isDetectionEnabled()
                && player.getSetbackTeleportUtil().hasAcceptedSpawnTeleport
                && !player.getSetbackTeleportUtil().insideUnloadedChunk()
                && !player.getSetbackTeleportUtil().shouldBlockMovement()
                && player.gamemode != GameMode.SPECTATOR && !player.isInBed
                && !player.compensatedEntities.self.isDead && !player.inVehicle()
                && player.cameraEntity.isSelf()
                && !player.canSkipTicks() && !player.serverTickFrozen;
        if (!canObserve || lastTeleport != player.lastServerTeleport) {
            observedWindow = false;
            lastTeleport = player.lastServerTeleport;
        }
        if (isTransaction(event.getPacketType()) && player.packetStateData.lastTransactionPacketWasValid) {
            long now = System.nanoTime();
            long playerClock = player.getPlayerClockAtLeast();
            long elapsed = now - lastTransTime;
            long clientElapsed = playerClock - clock;
            if (clock == 0 || elapsed > WINDOW_NANOS && clientElapsed > WINDOW_NANOS) {
                // Valid latency replies do not establish that the client is advancing game ticks.
                if (positions == 0 && ticks > 20 && observedWindow) {
                    flagAndAlert("time=" + TimeUnit.NANOSECONDS.toMillis(clientElapsed)
                            + "ms, lst=" + TimeUnit.NANOSECONDS.toMillis(elapsed) + "ms, positions=" + positions);
                } else {
                    reward();
                }
                player.compensatedEntities.entitiesRemovedThisTick.clear();
                player.compensatedWorld.removeInvalidPistonLikeStuff(oldTransId);
                positions = 0;
                ticks = 0;
                clock = playerClock;
                lastTransTime = now;
                oldTransId = player.lastTransactionSent.get();
                observedWindow = canObserve;
            }
            return;
        }
        if (event.isCancelled() || !canObserve) return;
        if (player.supportsEndTick() ? event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END
                : isTickPacket(event.getPacketType())) {
            ticks++;
        }
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION
                || event.getPacketType() == PacketType.Play.Client.PLAYER_POSITION) {
            positions++;
        }
    }

}
