package cc.watchneko.utils.latency;

import java.util.HashSet;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * Tracks the screens a Java client could be showing on its connection's packet thread.
 * Based on the split-state window tracking in CultAC, originally from Grim PR #2848 by ManInMyVan.
 */
public final class CompensatedOpenWindow {
    public static final int PLAYER_INVENTORY = 0;
    private static final int CLOSED = -1;
    private static final int UNKNOWN_SLOT_COUNT = -1;

    // Each entry represents a possible last server window change and the screens the client could have after it.
    private final NavigableMap<Long, PossibleWindow> possibleWindows = new TreeMap<>();
    private long nextChange;

    public CompensatedOpenWindow() {
        possibleWindows.put(0L, new PossibleWindow(new HashSet<>(Set.of(CLOSED)), UNKNOWN_SLOT_COUNT));
    }

    public ServerChange serverOpen(int windowId, boolean mayStayClosed) {
        return new ServerChange(++nextChange, windowId, mayStayClosed);
    }

    public ServerChange serverClose() {
        return new ServerChange(++nextChange, CLOSED, false);
    }

    public void mayHaveApplied(ServerChange change) {
        if (change.sequence() <= possibleWindows.firstKey() || possibleWindows.containsKey(change.sequence())) {
            return;
        }

        Set<Integer> screens = new HashSet<>(Set.of(change.windowId()));
        if (change.mayStayClosed()) {
            screens.add(CLOSED);
        }
        possibleWindows.put(change.sequence(), new PossibleWindow(screens, UNKNOWN_SLOT_COUNT));
    }

    public void confirm(ServerChange change) {
        confirm(change, UNKNOWN_SLOT_COUNT);
    }

    public void confirm(ServerChange change, int slotCount) {
        if (change.sequence() < possibleWindows.firstKey()) return;
        mayHaveApplied(change);
        if (slotCount >= 0) {
            Set<Integer> screens = possibleWindows.get(change.sequence()).screens();
            possibleWindows.put(change.sequence(), new PossibleWindow(screens, slotCount));
        }
        possibleWindows.headMap(change.sequence(), false).clear();
    }

    public void onPlayerInventoryOpened() {
        observe(PLAYER_INVENTORY, PLAYER_INVENTORY, true);
    }

    public void onContainerClick(int windowId) {
        if (windowId < 0) return;
        observe(windowId, windowId, false);
    }

    /** Returns the server open sequence if the client packet identifies a single container instance. */
    public long getContainerSequence(int windowId) {
        if (windowId <= PLAYER_INVENTORY) return -1;
        long sequence = -1;
        for (var entry : possibleWindows.entrySet()) {
            if (!entry.getValue().screens().contains(windowId)) continue;
            if (sequence != -1) return -1;
            sequence = entry.getKey();
        }
        return sequence;
    }

    public int getContainerSlotCount(int windowId) {
        if (possibleWindows.size() != 1) return UNKNOWN_SLOT_COUNT;
        long sequence = getContainerSequence(windowId);
        return sequence < 0 ? UNKNOWN_SLOT_COUNT : possibleWindows.get(sequence).slotCount();
    }

    public void onClientClose(int windowId) {
        if (windowId < 0) return;
        observe(windowId, CLOSED, false);
    }

    public void mayHaveClosed() {
        possibleWindows.lastEntry().getValue().screens().add(CLOSED);
    }

    private void observe(int windowId, int resultingWindow, boolean mayOpenPlayerInventory) {
        Long firstMatch = null;
        for (var entry : possibleWindows.entrySet()) {
            if (matches(entry.getValue().screens(), windowId, mayOpenPlayerInventory)) {
                firstMatch = entry.getKey();
                break;
            }
        }
        if (firstMatch == null) return;

        // It took at least this many server changes to produce the observed client packet.
        possibleWindows.headMap(firstMatch, false).clear();
        Set<Integer> screens = possibleWindows.get(firstMatch).screens();
        screens.clear();
        screens.add(resultingWindow);

        // A later server change may apply before or after this client packet was sent.
        for (PossibleWindow window : possibleWindows.tailMap(firstMatch, false).values()) {
            Set<Integer> laterScreens = window.screens();
            if (matches(laterScreens, windowId, mayOpenPlayerInventory)) {
                laterScreens.add(resultingWindow);
            }
        }
    }

    private static boolean matches(Set<Integer> screens, int windowId, boolean mayOpenPlayerInventory) {
        return screens.contains(windowId) || mayOpenPlayerInventory && screens.contains(CLOSED);
    }

    public boolean mustBeOpen() {
        for (PossibleWindow window : possibleWindows.values()) {
            if (window.screens().contains(CLOSED)) return false;
        }
        return true;
    }

    public boolean mustBeClosed() {
        for (PossibleWindow window : possibleWindows.values()) {
            Set<Integer> screens = window.screens();
            if (screens.size() != 1 || !screens.contains(CLOSED)) return false;
        }
        return true;
    }

    public record ServerChange(long sequence, int windowId, boolean mayStayClosed) {}

    private record PossibleWindow(Set<Integer> screens, int slotCount) {}
}
