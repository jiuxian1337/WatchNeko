package cc.watchneko.utils.latency;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCamera;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Tracks which entity the client's camera is attached to.
 *
 * <p>Spectators can attach their camera to another entity. While attached, the client still sends
 * interaction and movement packets, but those describe the spectated entity's surroundings rather
 * than the player's own body, so checks must not treat them as evidence. Free-flying spectators
 * keep their own camera and stay fully checkable.
 *
 * <p>The state is transaction-compensated because the camera switch only takes effect once the
 * client acknowledges the packet.
 *
 * <p>Initialisation is lazy: the owning {@link PlayerData} builds its entity tracker after the
 * check manager, so the self entity cannot be resolved from the constructor.
 */
public class CompensatedCameraEntity extends Check implements PacketCheck {
    private final ArrayDeque<PacketEntity> entities = new ArrayDeque<>(1);

    public CompensatedCameraEntity(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() != PacketType.Play.Server.CAMERA) return;

        int camera = new WrapperPlayServerCamera(event).getCameraId();
        player.sendTransaction();

        // The camera packet only applies after the client acknowledges it: record the attach, then
        // collapse the history to the newest attachment once the following transaction lands.
        player.latencyUtils.addRealTimeTaskWithNextTransaction(player.lastTransactionSent.get(), () -> {
            PacketEntity entity = player.compensatedEntities.getEntity(camera);
            if (entity != null) {
                entities.add(entity);
            }
        }, () -> {
            while (entities.size() > 1) {
                entities.poll();
            }

            if (entities.isEmpty()) {
                entities.add(player.compensatedEntities.self);
            }
        });
    }

    public boolean isSelf() {
        if (entities.isEmpty()) return true;

        PacketEntity self = player.compensatedEntities.self;
        for (PacketEntity entity : entities) {
            if (entity != self) return false;
        }

        return true;
    }

    public List<PacketEntity> getPossibilities() {
        return new ArrayList<>(entities);
    }

    public void reset() {
        entities.clear();
        entities.add(player.compensatedEntities.self);
    }
}
