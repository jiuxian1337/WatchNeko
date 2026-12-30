package cc.watchneko.utils.data;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.math.Vector3dm;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.teleport.RelativeFlag;
import com.github.retrooper.packetevents.util.Vector3d;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;

@AllArgsConstructor
@Getter
public class TeleportData {
    private static final boolean SERVER_STUPID_TELEPORT_SYSTEM = PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_21_2);

    Vector3d location;
    Vector3d velocity;
    RelativeFlag flags;
    @Setter
    int transaction;
    @Setter
    int teleportId;

    public void modifyVector(PlayerData player, Vector3dm vector) {
        final boolean isStupidTeleportSystem = SERVER_STUPID_TELEPORT_SYSTEM
                && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_2);
        if (!isStupidTeleportSystem) {
            if (!isRelativeX()) {
                vector.setX(0);
            }

            if (!isRelativeY()) {
                vector.setY(0);
                player.lastWasClimbing = 0; // Vertical movement reset
                player.canSwimHop = false; // Vertical movement reset
            }

            if (!isRelativeZ()) {
                vector.setZ(0);
            }
        }

        if (velocity != null && isStupidTeleportSystem) {
            if (flags.has(RelativeFlag.ROTATE_DELTA)) {
                double pitchRad = Math.toRadians(player.lastYRot - player.yRot);
                double yawRad = Math.toRadians(player.lastXRot - player.xRot);
                double pCos = Math.cos(pitchRad);
                double pSin = Math.sin(pitchRad);
                double vx = vector.getX();
                double yAfterPitch = vector.getY() * pCos + vector.getZ() * pSin;
                double zAfterPitch = vector.getZ() * pCos - vector.getY() * pSin;
                double yCos = Math.cos(yawRad);
                double ySin = Math.sin(yawRad);
                vector.setX(vx * yCos + zAfterPitch * ySin);
                vector.setY(yAfterPitch);
                vector.setZ(zAfterPitch * yCos - vx * ySin);
            }
            // WHAT WAS MOJANG THINKING MAKING TELEPORTS A REPLACEMENT PACKET FOR EXPLOSION VELOCITY /s
            if (isRelativeDeltaX()) {
                vector.setX(vector.getX() + velocity.getX());
            } else {
                vector.setX(velocity.getX());
            }

            if (isRelativeDeltaY()) {
                vector.setY(vector.getY() + velocity.getY());
            } else {
                vector.setY(velocity.getY());
                // Is this correct? Don't know don't care.
                player.lastWasClimbing = 0; // Vertical movement reset
                player.canSwimHop = false; // Vertical movement reset
            }

            if (isRelativeDeltaZ()) {
                vector.setZ(vector.getZ() + velocity.getZ());
            } else {
                vector.setZ(velocity.getZ());
            }
        }
    }

    public boolean isRelativeVelocity() {
        return isRelativeDeltaX() || isRelativeDeltaY() || isRelativeDeltaZ();
    }

    public boolean keepsVelocityX(PlayerData player) {
        return player.supportsEndTick() ? velocity == null || isRelativeDeltaX() : isRelativeX();
    }

    public boolean keepsVelocityY(PlayerData player) {
        return player.supportsEndTick() ? velocity == null || isRelativeDeltaY() : isRelativeY();
    }

    public boolean keepsVelocityZ(PlayerData player) {
        return player.supportsEndTick() ? velocity == null || isRelativeDeltaZ() : isRelativeZ();
    }

    public boolean isRelativeDeltaX() {
        return flags.has(RelativeFlag.DELTA_X);
    }

    public boolean isRelativeDeltaY() {
        return flags.has(RelativeFlag.DELTA_Y);
    }

    public boolean isRelativeDeltaZ() {
        return flags.has(RelativeFlag.DELTA_Z);
    }

    public boolean isRelativePos() {
        return isRelativeX() || isRelativeY() || isRelativeZ();
    }

    public boolean isRelativeX() {
        return flags.has(RelativeFlag.X.getMask());
    }

    public boolean isRelativeY() {
        return flags.has(RelativeFlag.Y.getMask());
    }

    public boolean isRelativeZ() {
        return flags.has(RelativeFlag.Z.getMask());
    }
}
