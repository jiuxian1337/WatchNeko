package cc.watchneko.checks.impl.combat;

import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;

@CheckData(name = "Hitboxes", setback = 10)
public final class Hitboxes extends AttackCheck {
    public Hitboxes(PlayerData player) {
        super(player, ResultType.HITBOX);
    }
}
