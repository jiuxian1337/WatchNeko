package cc.watchneko.utils.data.packetentity;

import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.math.VanillaMath;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.world.BlockFace;

import java.util.UUID;

public class PacketEntityShulker extends PacketEntity {
    public BlockFace facing = BlockFace.DOWN;
    private float peek;
    private float previousPeek;
    private float targetPeek;
    private BlockFace previousOpening = BlockFace.UP;

    public PacketEntityShulker(PlayerData player, UUID uuid, EntityType type, double x, double y, double z) {
        super(player, uuid, type, x, y, z);
    }

    public void setPeek(byte amount) {
        targetPeek = amount * 0.01F;
    }

    public void tickPeek() {
        previousPeek = peek;
        previousOpening = facing.getOppositeFace();
        peek = nextPeek();
    }

    private float nextPeek() {
        if (peek == targetPeek) return peek;
        return peek > targetPeek ? Math.min(1.0F, Math.max(targetPeek, peek - 0.05F))
                : Math.max(0.0F, Math.min(targetPeek, peek + 0.05F));
    }

    public PeekStep peekStep() {
        BlockFace opening = facing.getOppositeFace();
        float current = physicalPeek(peek);
        float previous = previousOpening == opening ? physicalPeek(previousPeek) : current;
        return new PeekStep(opening, previous, current, physicalPeek(nextPeek()), (float) getAttributeValue(Attributes.SCALE));
    }

    private static float physicalPeek(float amount) {
        return 0.5F - VanillaMath.sin((0.5F + amount) * (float) Math.PI) * 0.5F;
    }

    public record PeekStep(BlockFace opening, float previous, float current, float next, float scale) {
        public SimpleCollisionBox closedBox(SimpleCollisionBox reachBox) {
            // Reach uses a two-block shulker height. The movement shape starts as a cube.
            double closedScale = Math.min(3.0F, scale);
            double trim = (scale - closedScale) / 2;
            SimpleCollisionBox box = reachBox.copy().expand(-trim, 0, -trim);
            box.maxY -= 2.0 * scale - closedScale;
            return box;
        }

        public SimpleCollisionBox expand(SimpleCollisionBox box, double progress) {
            double distance = progress * Math.min(3.0F, scale);
            return box.copy().expandToCoordinate(opening.getModX() * distance, opening.getModY() * distance,
                    opening.getModZ() * distance);
        }

        public double growth(float from, float to) {
            return (to - from) * Math.min(3.0F, scale);
        }
    }
}
