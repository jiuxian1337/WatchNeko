// This file was designed and is an original check for Grim
// Copyright (C) 2021 DefineOutside
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see <http://www.gnu.org/licenses/>.
package cc.watchneko.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.player.PlayerData;

@CheckData(name = "Reach", setback = 10)
public final class Reach extends AttackCheck {
    private boolean cancelImpossibleHits;

    public Reach(PlayerData player) {
        super(player, ResultType.REACH);
    }

    @Override
    boolean blocksInvalidAttacks() {
        return shouldModifyPackets();
    }

    @Override
    boolean cancelAttack(AttackSnapshot attack) {
        return cancelImpossibleHits && shouldModifyPackets() && attack.isOutOfRange();
    }

    @Override
    public void onReload(ConfigManager config) {
        super.onReload(config);
        cancelImpossibleHits = config.getBooleanElse("Reach.block-impossible-hits", true);
    }
}
