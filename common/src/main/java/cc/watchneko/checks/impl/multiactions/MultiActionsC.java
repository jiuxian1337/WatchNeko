package cc.watchneko.checks.impl.multiactions;

import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.GuiMovementCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;

@CheckData(name = "MultiActionsC", description = "Clicked in inventory while moving", experimental = true)
public class MultiActionsC extends GuiMovementCheck {
    public MultiActionsC(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        super.onPacketReceive(event);
        if (event.getPacketType() == PacketType.Play.Client.CLICK_WINDOW) {
            observeGuiAction(event);
        }
    }
}
