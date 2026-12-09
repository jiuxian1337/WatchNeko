package cc.watchneko.checks.impl.autoblock;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;

@CheckData(
        name = "AutoBlockA",
        description = ""
)
public class AutoBlockA extends Check implements PacketCheck {
    public AutoBlockA(PlayerData player) {
        super(player);
    }
}
