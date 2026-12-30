package cc.watchneko.checks.impl.inventory;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.InventoryCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.inventory.inventory.MenuType;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.item.HashedStack;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemType;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow.WindowClickType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenWindow;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@CheckData(
        name = "InventoryH",
        description = "Regression analysis of inventory click distance and timing",
        decay = 0.05
)
public final class InventoryH extends InventoryCheck {
    private static final int WINDOW_SIZE = 15;
    private static final int CLOSE_WINDOW_SIZE = 10;
    private static final long MAX_CLICK_GAP_MS = 2000L;
    private static final double MAX_DISTANCE_SLOTS = 11.0;

    private Layout activeLayout = Layout.GRID_FALLBACK;
    private int lastContainerId;
    private int lastSlot = -1;
    private ItemType lastClickedItemType = ItemTypes.AIR;
    private long lastClickedTimestamp;

    private long clientTick;
    private long quickMoveTick = -1L;
    private ClickSample pendingQuickMove;

    private final List<ClickSample> samples = new ArrayList<>();

    public InventoryH(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        this.cancelVL = config.getIntElse(getConfigName() + ".cancelvl", 1);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled()) return;

        var type = event.getPacketType();
        if (type == PacketType.Play.Server.OPEN_WINDOW) {
            synchronizeWindowChange(event, Layout.fromOpenWindow(new WrapperPlayServerOpenWindow(event)));
        } else if (type == PacketType.Play.Server.CLOSE_WINDOW
                || type == PacketType.Play.Server.OPEN_HORSE_WINDOW
                || type == PacketType.Play.Server.RESPAWN) {
            synchronizeWindowChange(event, Layout.GRID_FALLBACK);
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        super.onPacketReceive(event);
        if (!isDetectionEnabled() || event.isCancelled()) return;

        var type = event.getPacketType();
        if (isTickPacketIncludingNonMovement(type)) {
            clientTick++;
            if (pendingQuickMove != null && quickMoveTick != clientTick) {
                finishQuickMove();
            }
            return;
        }
        if (type == PacketType.Play.Client.CLICK_WINDOW) {
            handleClickWindow(new WrapperPlayClientClickWindow(event));
        } else if (type == PacketType.Play.Client.CLOSE_WINDOW) {
            handleCloseWindow();
        }
    }

    private void synchronizeWindowChange(PacketSendEvent event, Layout layout) {
        event.getTasksAfterSend().add(() -> {
            if (event.isCancelled()) return;
            int nextTransaction = player.lastTransactionSent.get() + 1;
            player.sendTransaction();
            int proof = Math.max(nextTransaction, player.lastTransactionSent.get());
            player.latencyUtils.addRealTimeTask(proof, () -> {
                resetCursor();
                activeLayout = layout;
                if (isDebug()) {
                    debug("window-sync layout=" + (layout == Layout.GRID_FALLBACK ? "GRID_FALLBACK" : "MENU(" + layout.x.length + ")"));
                }
            });
        });
    }

    private void handleClickWindow(WrapperPlayClientClickWindow click) {
        if (player.gamemode == GameMode.CREATIVE) {
            if (isDebug()) {
                debug("skip creative");
            }
            return;
        }

        int containerId = click.getWindowId();
        int slot = click.getSlot();
        WindowClickType clickType = click.getWindowClickType();
        ItemType itemType = resolveItemType(click);

        boolean primaryQuickMove = clickType == WindowClickType.QUICK_MOVE && click.getButton() == 0 && slot >= 0;
        if (primaryQuickMove && quickMoveTick == clientTick && lastContainerId == containerId && slot != lastSlot
                && (itemType == lastClickedItemType || itemType == ItemTypes.AIR || lastClickedItemType == ItemTypes.AIR)) {
            // Shift-double-click visits matching slots in a single client tick without moving the cursor.
            if (isDebug()) {
                debug("skip shift-double-click slot=" + slot + " item=" + itemName(itemType) + " tick=" + clientTick);
            }
            pendingQuickMove = null;
            lastClickedTimestamp = 0L;
            if (itemType != ItemTypes.AIR) {
                lastClickedItemType = itemType;
            }
            return;
        }

        finishQuickMove();
        if (primaryQuickMove) {
            quickMoveTick = clientTick;
        }

        long now = System.currentTimeMillis();
        long elapsed = now - lastClickedTimestamp;
        String skipReason = skipReason(elapsed, containerId, slot, clickType, itemType);
        if (skipReason == null) {
            Layout layout = containerId == 0 ? Layout.player(player.getClientVersion()) : activeLayout;
            double distance = Math.min(layout.distance(lastSlot, slot), MAX_DISTANCE_SLOTS);
            ClickSample sample = new ClickSample(distance, elapsed / 1000.0);
            if (primaryQuickMove) {
                pendingQuickMove = sample;
            } else {
                samples.add(sample);
            }
            if (isDebug()) {
                debug(String.format(Locale.ROOT,
                        "sample type=%s btn=%d win=%d slot=%d->%d item=%s dt=%dms dist=%.2f pending=%s samples=%d/%d",
                        clickType, click.getButton(), containerId, lastSlot, slot, itemName(itemType),
                        elapsed, distance, primaryQuickMove, samples.size(), WINDOW_SIZE));
            }
        } else if (isDebug()) {
            debug(String.format(Locale.ROOT,
                    "ignore(%s) type=%s btn=%d win=%d slot=%d->%d item=%s->%s dt=%dms samples=%d/%d",
                    skipReason, clickType, click.getButton(), containerId, lastSlot, slot,
                    itemName(lastClickedItemType), itemName(itemType),
                    lastClickedTimestamp == 0L ? -1L : elapsed, samples.size(), WINDOW_SIZE));
        }

        if (samples.size() >= WINDOW_SIZE) {
            String reason = evaluate(true);
            samples.subList(0, (int) (samples.size() * (2.0 / 3.0))).clear();
            if (reason == null) {
                reward();
            } else if (flagAndAlert(reason)) {
                pendingQuickMove = null;
                quickMoveTick = -1L;
                resetCursor();
                if (shouldCancel() && shouldModifyPackets() && !player.noSetbackPermission && !isNoSetbackPermission()) {
                    if (isDebug()) {
                        debug("close-inventory vl=" + violations);
                    }
                    closeInventory();
                }
                return;
            }
        }

        lastContainerId = containerId;
        lastSlot = slot;
        lastClickedItemType = itemType;
        lastClickedTimestamp = now;
    }

    private void handleCloseWindow() {
        resetCursor();
        if (samples.size() < CLOSE_WINDOW_SIZE) {
            if (isDebug()) {
                debug("close-window samples=" + samples.size() + "/" + WINDOW_SIZE + " (insufficient)");
            }
            return;
        }
        boolean fullWindow = samples.size() >= WINDOW_SIZE;
        String reason = evaluate(fullWindow);
        if (fullWindow || reason != null) {
            samples.subList(0, (int) (samples.size() * (2.0 / 3.0))).clear();
        }
        if (reason != null) {
            flagAndAlert(reason);
        }
    }

    private String skipReason(long elapsed, int containerId, int slot, WindowClickType clickType, ItemType itemType) {
        if (lastClickedTimestamp == 0L) return "first";
        if (elapsed < 0L || elapsed > MAX_CLICK_GAP_MS) return "gap";
        if (containerId != lastContainerId) return "container";
        if (slot == lastSlot || slot == -999 || lastSlot == -999) return "slot";
        if (itemType == ItemTypes.AIR) return "air";
        if (clickType == WindowClickType.QUICK_CRAFT) return "type";
        if (itemType == lastClickedItemType
                && clickType != WindowClickType.THROW
                && clickType != WindowClickType.QUICK_MOVE
                && clickType != WindowClickType.SWAP) return "same-item";
        return null;
    }

    private String evaluate(boolean fullWindow) {
        int n = samples.size();
        double sumDistance = 0.0;
        double sumTime = 0.0;
        for (ClickSample sample : samples) {
            sumDistance += sample.distance;
            sumTime += sample.seconds;
        }

        double meanDistance = sumDistance / n;
        double meanTime = sumTime / n;
        double varDistance = 0.0;
        double varTime = 0.0;
        double covariance = 0.0;
        for (ClickSample sample : samples) {
            double dx = sample.distance - meanDistance;
            double dy = sample.seconds - meanTime;
            varDistance += dx * dx;
            varTime += dy * dy;
            covariance += dx * dy;
        }
        varDistance /= n;
        varTime /= n;
        covariance /= n;

        // Closed-form OLS slope of time on (distance / 10), equivalent to solving A * [a, b]^T = t via pseudoinverse.
        double slope = varDistance > 0.0 ? (10.0 * covariance / varDistance) : Double.NaN;
        double pearson = (varDistance > 0.0 && varTime > 0.0)
                ? (covariance / Math.sqrt(varDistance * varTime))
                : Double.NaN;
        double averageSpeed = meanDistance / (meanTime == 0.0 ? 0.01 : meanTime);

        String verdict = null;
        double speedLimit = fullWindow ? 23.0 : 26.0;
        if (averageSpeed > 32.0 || (averageSpeed > speedLimit && meanDistance > 1.7)) {
            verdict = String.format(Locale.ROOT, "item-speed %.2f s/s", averageSpeed);
        } else if (varDistance > 0.1 && slope > 0.3 && averageSpeed > 17.0) {
            verdict = String.format(Locale.ROOT, "item-speed slope=%.2f speed=%.2f s/s", slope, averageSpeed);
        } else if (varDistance > 1.5 && varTime < 0.0025
                && (varTime < 0.001 || Double.isNaN(slope) || slope < 0.2 || pearson < 0.4)) {
            verdict = String.format(Locale.ROOT, "variance-mismatch varD=%.2f varT=%.4f", varDistance, varTime);
        } else if (fullWindow && varDistance >= 1.5 && meanDistance >= 1.8 && averageSpeed > 12.0
                && (slope < 0.1 || pearson < 0.1)) {
            verdict = String.format(Locale.ROOT, "distance-indifferent slope=%.2f r=%.2f meanD=%.2f varD=%.2f",
                    slope, pearson, meanDistance, varDistance);
        }

        if (isDebug()) {
            debug(String.format(Locale.ROOT,
                    "eval n=%d full=%s meanD=%.2f meanT=%.3f varD=%.2f varT=%.4f cov=%.4f slope=%.2f r=%.2f speed=%.2f verdict=%s",
                    n, fullWindow, meanDistance, meanTime, varDistance, varTime, covariance, slope, pearson, averageSpeed,
                    verdict != null ? verdict : "PASS"));
        }
        return verdict;
    }

    private void debug(String message) {
        LogUtil.info("[InventoryH] " + player.getName() + " " + message);
    }

    private static String itemName(ItemType type) {
        return type != null ? type.getName().toString() : "null";
    }

    private void finishQuickMove() {
        if (pendingQuickMove != null) {
            samples.add(pendingQuickMove);
            pendingQuickMove = null;
        }
        quickMoveTick = -1L;
    }

    private void resetCursor() {
        finishQuickMove();
        lastClickedTimestamp = 0L;
        lastSlot = -1;
        lastClickedItemType = ItemTypes.AIR;
        activeLayout = Layout.GRID_FALLBACK;
    }

    private static ItemType resolveItemType(WrapperPlayClientClickWindow click) {
        ItemStack carried = click.getCarriedItemStack();
        if (carried != null && !carried.isEmpty()) {
            return carried.getType();
        }
        HashedStack hashedCarried = click.getCarriedHashedStack().orElse(null);
        if (hashedCarried != null) {
            return hashedCarried.getItem();
        }
        // On 1.17+ clients, shift-clicks, swaps, drops, and placements leave the cursor empty and report changed slots.
        Map<Integer, ItemStack> slots = click.getSlots().orElse(null);
        if (slots != null) {
            for (ItemStack changed : slots.values()) {
                if (changed != null && !changed.isEmpty()) {
                    return changed.getType();
                }
            }
        }
        Map<Integer, Optional<HashedStack>> hashedSlots = click.getHashedSlots();
        if (hashedSlots != null) {
            for (Optional<HashedStack> changed : hashedSlots.values()) {
                if (changed.isPresent()) {
                    return changed.get().getItem();
                }
            }
        }
        return ItemTypes.AIR;
    }

    private record ClickSample(double distance, double seconds) {}

    /** Vanilla GUI slot coordinates in pixels from the menu origin, normalized to 18px slot pitch. */
    private static final class Layout {
        private static final int PITCH = 18;
        static final Layout GRID_FALLBACK = new Layout(0);

        private static final Layout PLAYER_MODERN = new Layout(46)
                .slot(0, 154, 28).grid(1, 2, 2, 98, 18).grid(5, 1, 4, 8, 8).playerStorage(9, 84).slot(45, 77, 62);
        private static final Layout PLAYER_LEGACY = new Layout(45)
                .slot(0, 144, 36).grid(1, 2, 2, 88, 26).grid(5, 1, 4, 8, 8).playerStorage(9, 84);
        private static final Layout[] CHEST_BY_ROWS = {null, chest(1), chest(2), chest(3), chest(4), chest(5), chest(6)};
        private static final Layout SHULKER_BOX = new Layout(63).grid(0, 9, 3, 8, 18).playerStorage(27, 84);
        private static final Layout CRAFTING = new Layout(46).slot(0, 124, 35).grid(1, 3, 3, 30, 17).playerStorage(10, 84);
        private static final Layout HOPPER = new Layout(41).grid(0, 5, 1, 44, 20).playerStorage(5, 51);
        private static final Layout FURNACE = new Layout(39).slot(0, 56, 17).slot(1, 56, 53).slot(2, 116, 35).playerStorage(3, 84);
        private static final Layout DISPENSER = new Layout(45).grid(0, 3, 3, 62, 17).playerStorage(9, 84);

        private final int[] x;
        private final int[] y;

        private Layout(int slotCount) {
            this.x = new int[slotCount];
            this.y = new int[slotCount];
        }

        private static Layout chest(int rows) {
            return new Layout(rows * 9 + 36).grid(0, 9, rows, 8, 18).playerStorage(rows * 9, 18 + rows * PITCH + 13);
        }

        static Layout player(ClientVersion version) {
            return version.isOlderThan(ClientVersion.V_1_9) ? PLAYER_LEGACY : PLAYER_MODERN;
        }

        static Layout fromOpenWindow(WrapperPlayServerOpenWindow open) {
            if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_14)) {
                return switch (MenuType.getMenuType(open.getType())) {
                    case GENERIC_9x1 -> CHEST_BY_ROWS[1];
                    case GENERIC_9x2 -> CHEST_BY_ROWS[2];
                    case GENERIC_9x3 -> CHEST_BY_ROWS[3];
                    case GENERIC_9x4 -> CHEST_BY_ROWS[4];
                    case GENERIC_9x5 -> CHEST_BY_ROWS[5];
                    case GENERIC_9x6 -> CHEST_BY_ROWS[6];
                    case SHULKER_BOX -> SHULKER_BOX;
                    case CRAFTING -> CRAFTING;
                    case HOPPER -> HOPPER;
                    case FURNACE, BLAST_FURNACE, SMOKER -> FURNACE;
                    case GENERIC_3x3 -> DISPENSER;
                    default -> GRID_FALLBACK;
                };
            }
            String legacyType = open.getLegacyType();
            if (legacyType == null) return GRID_FALLBACK;
            return switch (legacyType.toLowerCase(Locale.ROOT)) {
                case "minecraft:chest", "minecraft:container" -> {
                    int slots = open.getLegacySlots();
                    int rows = slots / 9;
                    yield (slots % 9 == 0 && rows >= 1 && rows <= 6) ? CHEST_BY_ROWS[rows] : GRID_FALLBACK;
                }
                case "minecraft:shulker_box" -> SHULKER_BOX;
                case "minecraft:crafting_table", "minecraft:crafting" -> CRAFTING;
                case "minecraft:hopper" -> HOPPER;
                case "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker" -> FURNACE;
                case "minecraft:dispenser", "minecraft:dropper" -> DISPENSER;
                default -> GRID_FALLBACK;
            };
        }

        private Layout slot(int index, int left, int top) {
            x[index] = left;
            y[index] = top;
            return this;
        }

        private Layout grid(int firstSlot, int columns, int rows, int left, int top) {
            for (int i = 0; i < columns * rows; i++) {
                slot(firstSlot + i, left + (i % columns) * PITCH, top + (i / columns) * PITCH);
            }
            return this;
        }

        private Layout playerStorage(int firstSlot, int top) {
            return grid(firstSlot, 9, 3, 8, top).grid(firstSlot + 27, 9, 1, 8, top + 58);
        }

        double distance(int from, int to) {
            if (from < 0 || from >= x.length || to < 0 || to >= x.length) {
                return Math.hypot((from % 9) - (to % 9), (from / 9) - (to / 9));
            }
            return Math.hypot((x[from] - x[to]) / (double) PITCH, (y[from] - y[to]) / (double) PITCH);
        }
    }
}
