package cc.watchneko.checks.impl.aim;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;

@CheckData(name = "AimZ", description = "Repeated square-root braking and clipped turn endings", setback = -1)
public final class AimZ extends Check {
    public AimZ(PlayerData player) {
        super(player);
    }
}
