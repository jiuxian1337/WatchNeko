package cc.watchneko.utils.anticheat.update;

import java.util.ArrayList;
import java.util.List;

/**
 * The ordered stream of rotation updates a player produced, plus the attack signal anchored in it.
 *
 * <p>A check consumes this seam instead of parsing {@code PacketType.Play.Client.INTERACT_ENTITY}
 * itself. It records two things:
 *
 * <ul>
 *   <li>that a rotation update was observed, which advances the sequence position;
 *   <li>that an attack was observed, which is anchored at the current sequence position and handed to
 *       every {@link AttackSignalListener}.
 * </ul>
 *
 * <p>The position is a count of rotation updates, not wall-clock time. It does not depend on PacketEvents.
 */
public final class RotationSequence {
    private final List<AttackSignalListener> listeners = new ArrayList<>(2);
    private long position;

    public void addListener(final AttackSignalListener listener) {
        listeners.add(listener);
    }

    /** Records that one more rotation update was observed. */
    public void onRotationUpdate(final RotationUpdate update) {
        position++;
    }

    /**
     * How many rotation updates have been observed so far.
     *
     * <p>This is the coordinate an {@link AttackAnchor} is expressed in, so a check keeping its own window
     * of rotation updates needs it to line the two up.
     */
    public long position() {
        return position;
    }

    /** Records that an attack was observed, anchored at the current rotation-update position. */
    public void onAttackObserved(final int entityId) {
        final AttackAnchor anchor = new AttackAnchor(position, entityId);
        for (final AttackSignalListener listener : listeners) {
            listener.onAttack(anchor);
        }
    }
}
