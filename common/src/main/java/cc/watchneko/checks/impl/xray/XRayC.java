package cc.watchneko.checks.impl.xray;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.util.Vector3i;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

@CheckData(name = "XRayC", alternativeName = "XRayF", description = "Consecutive small ore veins targeted while enclosed", setback = -1)
public final class XRayC extends Check {
    private static final long IDLE_EXPIRY = TimeUnit.MINUTES.toNanos(15);
    private int consecutive;
    private long lastDiscovery;
    private double score;

    public XRayC(PlayerData player) {
        super(player);
    }

    void observe(XRaySettings.SmallVeins config, UUID world, Vector3i position, long now, MiningSample sample,
                 @Nullable Long enclosedStart) {
        MiningSample.SmallVein vein = sample.smallVein();
        if (!config.targets().includes(sample.material()) || vein == null
                || vein.discovery() == MiningSample.Discovery.PREVIOUS) return;
        if ((consecutive != 0 || score != 0) && now - lastDiscovery >= IDLE_EXPIRY) {
            consecutive = 0;
            score = 0;
        }
        lastDiscovery = now;
        if (vein.discovery() != MiningSample.Discovery.FIRST || vein.environment() != MiningSample.Environment.ENCLOSED
                || vein.size() >= config.smallSize() || vein.reveal() == null || !vein.reveal().follows(enclosedStart)) {
            consecutive = 0;
            return;
        }
        if (++consecutive < config.triggerCount()) return;
        consecutive = 0;
        if (++score < config.targets().buffer()) return;
        score = 0;
        flagAndAlert("world=" + world + " pos=" + position.x + "/" + position.y + "/" + position.z
                + " ore=" + sample.material() + " streak=" + config.triggerCount() + " size=" + vein.size()
                + " face-connected-size=" + vein.faceConnectedSize());
    }

    void interruptStreak() {
        consecutive = 0;
    }

    void resetSampling() {
        consecutive = 0;
        score = 0;
    }
}
