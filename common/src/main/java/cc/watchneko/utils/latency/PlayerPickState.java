package cc.watchneko.utils.latency;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Only the remote player's crosshair box uses these fields. Movement and combat keep their own boxes. */
public final class PlayerPickState {
    private final Map<UUID, PlayerInfo> profiles = new HashMap<>();
    private final Int2ObjectOpenHashMap<PlayerInfo> spawnProfiles = new Int2ObjectOpenHashMap<>();
    private boolean profileMembershipKnown = true;

    private static final class PlayerInfo {
        Pending<GameMode> mode;
    }

    // Each write owns a distinct slot. A delayed receipt cannot confirm a newer update or a reused ID.
    private static final class Pending<T> {
        T confirmed;
    }

    private static <T> void track(MovementReceipts receipts, T value, Consumer<Pending<T>> install) {
        var slot = new Pending<T>();
        receipts.packetWritten(() -> install.accept(slot), receipt -> slot.confirmed = value);
    }

    public void onInfo(PacketSendEvent event, WrapperPlayServerPlayerInfoUpdate original, MovementReceipts receipts) {
        event.getTasksAfterSend().add(() -> {
            if (event.isCancelled()) return;
            var info = !event.needsReEncode() ? original :
                    event.getLastUsedWrapper() instanceof WrapperPlayServerPlayerInfoUpdate sent ? sent : null;
            if (info == null) {
                receipts.packetWritten(this::invalidateProfiles, receipt -> {});
                return;
            }
            boolean add = info.getActions().contains(WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER);
            boolean update = info.getActions().contains(WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_GAME_MODE);
            if (!add && !update) return;
            for (var entry : info.getEntries()) {
                UUID id = entry.getGameProfile().getUUID();
                track(receipts, update ? entry.getGameMode() : GameMode.SURVIVAL, slot -> {
                    var profile = add ? profiles.computeIfAbsent(id, key -> new PlayerInfo()) : profiles.get(id);
                    if (profile != null && (update || profile.mode == null)) {
                        // An add can leave a preexisting client entry in place.
                        profile.mode = update || profileMembershipKnown ? slot : new Pending<>();
                    }
                });
            }
        });
    }

    public void onRemove(PacketSendEvent event, WrapperPlayServerPlayerInfoRemove original, MovementReceipts receipts) {
        event.getTasksAfterSend().add(() -> {
            if (event.isCancelled()) return;
            var remove = !event.needsReEncode() ? original :
                    event.getLastUsedWrapper() instanceof WrapperPlayServerPlayerInfoRemove sent ? sent : null;
            if (remove == null) {
                receipts.packetWritten(this::invalidateProfiles, receipt -> {});
            } else {
                var ids = List.copyOf(remove.getProfileIds());
                receipts.packetWritten(() -> ids.forEach(profiles::remove), receipt -> {});
            }
        });
    }

    public void onSpawn(PacketSendEvent event, int id, UUID uuid, MovementReceipts receipts) {
        receipts.after(event, () -> {
            removeEntity(id);
            // The client can retain this player info object after its UUID leaves the list.
            var info = profiles.get(uuid);
            if (info != null) spawnProfiles.put(id, info);
        }, receipt -> {});
    }

    public GameMode mode(int id, UUID uuid) {
        var profile = profiles.get(uuid);
        return profile == null || profile != spawnProfiles.get(id) ? null : profile.mode.confirmed;
    }

    public void removeEntity(int id) {
        spawnProfiles.remove(id);
    }

    public void beginWorld() {
        spawnProfiles.clear();
    }

    private void invalidateProfiles() {
        profiles.clear();
        profileMembershipKnown = false;
    }
}
