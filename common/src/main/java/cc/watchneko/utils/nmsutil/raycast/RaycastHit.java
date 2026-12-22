package cc.watchneko.utils.nmsutil.raycast;

import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.List;
import java.util.Set;

public sealed interface RaycastHit permits RaycastHit.Block, RaycastHit.Entity, RaycastHit.Miss, RaycastHit.Ambiguous {
    record Block(Vector3i position, BlockFace face, Vector3d point, double distance, int stateId,
                 boolean inside) implements RaycastHit {}

    record EntityBox(Vector3d anchor, double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {}

    record Entity(int entityId, Vector3d point, Vector3d localPoint, double distance, EntityBox source) implements RaycastHit {}

    record Miss() implements RaycastHit {}

    record Ambiguous(List<RaycastHit> candidates, Set<RaycastCompleteness> incomplete) implements RaycastHit {
        public Ambiguous {
            candidates = List.copyOf(candidates);
            incomplete = Set.copyOf(incomplete);
        }
    }
}
