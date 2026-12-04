package cc.watchneko.checks.impl.badpackets;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.Combat;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClientStatus;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCombatEvent;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDeathCombatEvent;

@CheckData(name = "BadPacketsM", description = "Tried to respawn while alive", experimental = true)
public class BadPacketsM extends Check implements PacketCheck {
    // not a boolean because the server could send packets that cause
    // the client to send a respawn packet before it receives the first
    private int exempt;
    // The client reopens the death screen after respawning while it stays enabled.
    private boolean menu;

    public BadPacketsM(final PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!event.isCancelled() && event.getPacketType() == PacketType.Play.Client.CLIENT_STATUS
                && new WrapperPlayClientClientStatus(event).getAction() == WrapperPlayClientClientStatus.Action.PERFORM_RESPAWN) {
            if (exempt > 0) {
                exempt--;
                return;
            }

            if (!player.compensatedEntities.self.isDead && !menu) {
                // Don't cancel: a false positive would leave the client stuck on the death screen.
                flagAndAlert();
            }

            menu = player.compensatedEntities.self.isDead && player.packetStateData.showsDeathScreen;
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled()) return;
        if (player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8)) return;

        if (event.getPacketType() == PacketType.Play.Server.CHANGE_GAME_STATE) {
            WrapperPlayServerChangeGameState packet = new WrapperPlayServerChangeGameState(event);
            if (packet.getReason() != WrapperPlayServerChangeGameState.Reason.WIN_GAME) return;

            if (packet.getValue() != 0 && packet.getValue() != 1) {
                return; // client ignores this
            }

            exemptAfterSend(event, () -> {
                // we COULD get a DEATH_COMBAT_EVENT/COMBAT_EVENT while the credits are rolling, (IF packet.getValue == 1)
                // but this can only cause at most one false negative (for each of this packet sent)
                exempt++;
                menu = false;
            });
        }

        if (event.getPacketType() == PacketType.Play.Server.DEATH_COMBAT_EVENT
                && new WrapperPlayServerDeathCombatEvent(event).getPlayerId() == player.entityID) {
            exemptAfterSend(event, this::onDeathCombatEvent);
        }

        if (event.getPacketType() == PacketType.Play.Server.COMBAT_EVENT) {
            WrapperPlayServerCombatEvent packet = new WrapperPlayServerCombatEvent(event);
            if (packet.getCombat() == Combat.ENTITY_DEAD && packet.getPlayerId() == player.entityID) {
                exemptAfterSend(event, this::onDeathCombatEvent);
            }
        }
    }

    private void exemptAfterSend(PacketSendEvent event, Runnable task) {
        event.getTasksAfterSend().add(() -> {
            if (!event.isCancelled()) player.addRealTimeTaskNow(task);
        });
    }

    private void onDeathCombatEvent() {
        if (player.packetStateData.showsDeathScreen) {
            menu = true;
        } else {
            exempt++;
        }
    }

    public void handleRespawn() {
        exempt = 0;
        menu = false; // the client closes any open screens on respawn
    }

    // the menu is actually kept when the player's health is set to >0
    public void onDeath() {
        if (player.packetStateData.showsDeathScreen) {
            menu = true;
        }
    }
}
