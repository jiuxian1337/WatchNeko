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
    private final Streak streak = new Streak();

    public XRayC(PlayerData player) {
        super(player);
    }

    void observe(XRaySettings.SmallVeins config, UUID world, Vector3i position, long now, MiningSample sample,
                 @Nullable Long enclosedStart) {
        MiningSample.SmallVein vein = sample.smallVein();
        if (!config.targets().includes(sample.material()) || vein == null) return;
        if (streak.add(vein, enclosedStart, now, IDLE_EXPIRY, config)) {
            flagAndAlert("world=" + world + " pos=" + position.x + "/" + position.y + "/" + position.z
                    + " ore=" + sample.material() + " streak=" + config.triggerCount() + " size=" + vein.size()
                    + " face-connected-size=" + vein.faceConnectedSize());
        }
    }

    void interruptStreak() {
        streak.consecutive = 0;
    }

    void resetSampling() {
        streak.consecutive = 0;
        streak.score = 0;
    }

    static final class Streak {
        private int consecutive;
        private long lastDiscovery;
        private double score;

        boolean add(MiningSample.SmallVein vein, @Nullable Long enclosedStart, long now, long expiry,
                    XRaySettings.SmallVeins settings) {
            if (vein.discovery() == MiningSample.Discovery.PREVIOUS) return false;
            if ((consecutive != 0 || score != 0) && now - lastDiscovery >= expiry) {
                consecutive = 0;
                score = 0;
            }
            lastDiscovery = now;
            if (vein.discovery() != MiningSample.Discovery.FIRST || vein.environment() != MiningSample.Environment.ENCLOSED
                    || vein.size() >= settings.smallSize() || vein.reveal() == null || !vein.reveal().follows(enclosedStart)) {
                consecutive = 0;
                return false;
            }
            if (++consecutive < settings.triggerCount()) return false;
            consecutive = 0;
            if (++score < settings.targets().buffer()) return false;
            score = 0;
            return true;
        }
    }
}
