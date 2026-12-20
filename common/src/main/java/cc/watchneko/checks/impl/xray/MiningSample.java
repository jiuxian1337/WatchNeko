package cc.watchneko.checks.impl.xray;

import com.github.retrooper.packetevents.util.Vector3i;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/** A confirmed world change, with evidence captured before the block was removed. */
public record MiningSample(String material, @Nullable Ore ore, @Nullable SmallVein smallVein, @Nullable AirSample nearbyAir) {
    public enum Environment {
        ENCLOSED, OPEN, UNKNOWN
    }

    public enum Discovery {
        FIRST, PREVIOUS, UNKNOWN
    }

    public record Ore(Discovery discovery, Environment blastEnvironment, Environment pathEnvironment,
                      @Nullable BlastExposure blast, @Nullable Reveal reveal) {}

    public record SmallVein(Discovery discovery, int size, int faceConnectedSize, Environment environment,
                            @Nullable Reveal reveal) {}

    public record BlastExposure(long id, boolean exact, long nanos, @Nullable UUID originator) {
        public static final BlastExposure NO_MATCH = new BlastExposure(0, false, 0, null);

        boolean wasTargetedBeforeBlast(UUID miner, @Nullable Long enclosedStart) {
            return id != 0 && !miner.equals(originator) && enclosedStart != null && nanos - enclosedStart > 0;
        }
    }

    public record Reveal(Vector3i openedAt, long nanos) {
        boolean follows(@Nullable Long enclosedStart) {
            return enclosedStart != null && nanos - enclosedStart > 0;
        }
    }

    /** The alert reports density among all cells; only air cells count towards cave evidence. */
    public record AirSample(int artificial, int sampledCells, boolean naturalOpening) {}
}
