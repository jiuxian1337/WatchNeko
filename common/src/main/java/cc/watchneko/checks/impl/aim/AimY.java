package cc.watchneko.checks.impl.aim;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;

@CheckData(name = "AimY", description = "Periodic cross-axis rotation disturbance corroborated by braking shape", setback = -1)
public final class AimY extends Check {
    public AimY(PlayerData player) {
        super(player);
    }
}
