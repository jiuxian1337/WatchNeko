package cc.watchneko.manager;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.CombatPackets;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import lombok.Getter;

@Getter
public class ActionManager extends Check implements PacketCheck {
    private boolean attacking = false;
    private long lastAttack = 0;

    public ActionManager(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        int target = CombatPackets.attackTarget(event);
        if (target >= 0) {
            onAttackObserved(target);
        } else if (isTickPacketIncludingNonMovement(event.getPacketType())) {
            player.totalFlyingPacketsSent++;
            player.incrementRespawnTick();
            attacking = false;
        }
    }

    /**
     * Records one observed attack. The packet entry point above is only an adapter onto this method, so
     * the attack signal can be produced without a PacketEvents event.
     *
     * <p>Beyond the existing time-based bookkeeping this publishes the attack into the player's
     * {@link cc.watchneko.utils.anticheat.update.RotationSequence}, anchoring it at its position in the
     * rotation-update sequence.
     */
    public void onAttackObserved(final int entityId) {
        player.totalFlyingPacketsSent = 0;
        attacking = true;
        lastAttack = System.currentTimeMillis();
        player.rotationSequence.onAttackObserved(entityId);
    }

    public boolean hasAttackedSince(long time) {
        return System.currentTimeMillis() - lastAttack < time;
    }
}
