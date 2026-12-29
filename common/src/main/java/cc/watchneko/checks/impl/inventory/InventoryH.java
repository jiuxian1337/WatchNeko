package cc.watchneko.checks.impl.inventory;

import ac.grim.grimac.api.config.ConfigManager;
import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.math.GrimMath;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.item.HashedStack;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemType;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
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
        configName = "InventoryH",
        description = "Regression analysis of inventory click distance and timing",
        decay = 0.05
)
public final class InventoryH extends Check implements PacketCheck {
    private static final int MIN_EVALUATION_SAMPLES = 30;
    private static final long MAX_CLICK_GAP_MS = 2000L;
    private static final double MAX_DISTANCE_SLOTS = 11.0;
    private static final double INTERNAL_VL_MITIGATION_THRESHOLD = 100.0;

    private volatile long mitigateDamageMs = 3000L;

    private InventorySlotLayout activeLayout = InventorySlotLayout.GRID_FALLBACK;
    private int lastContainerId;
    private int lastSlot = -1;
    private ItemType lastClickedItemType = ItemTypes.AIR;
    private long lastClickedTimestamp;

    private long clientTick;
    private long quickMoveTick = -1L;
    private ClickSample pendingQuickMove;

    private final List<ClickSample> samples = new ArrayList<>();
    private double internalVl;
    private long lastVlDecayMs;

    public InventoryH(PlayerData player) {
        super(player);
    }

    @Override
    public void onReload(ConfigManager config) {
        mitigateDamageMs = Math.max(0L, config.getLongElse("InventoryH.mitigate-damage-ms", 3000L));
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled()) return;

        var type = event.getPacketType();
        if (type == PacketType.Play.Server.OPEN_WINDOW) {
            InventorySlotLayout layout = InventorySlotLayout.fromOpenWindow(new WrapperPlayServerOpenWindow(event));
            synchronizeWindowChange(event, layout);
        } else if (type == PacketType.Play.Server.CLOSE_WINDOW
                || type == PacketType.Play.Server.OPEN_HORSE_WINDOW
                || type == PacketType.Play.Server.RESPAWN) {
            synchronizeWindowChange(event, InventorySlotLayout.GRID_FALLBACK);
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!isDetectionEnabled() || event.isCancelled()) return;

        var type = event.getPacketType();
        if (isTickPacketIncludingNonMovement(type)) {
            clientTick++;
            return;
        }
        if (type == PacketType.Play.Client.CLICK_WINDOW) {
            handleClickWindow(new WrapperPlayClientClickWindow(event));
        } else if (type == PacketType.Play.Client.CLOSE_WINDOW) {
            handleCloseWindow();
        }
    }

    private void synchronizeWindowChange(PacketSendEvent event, InventorySlotLayout layout) {
        event.getTasksAfterSend().add(() -> {
            if (event.isCancelled()) return;
            int nextTransaction = player.lastTransactionSent.get() + 1;
            player.sendTransaction();
            int proof = Math.max(nextTransaction, player.lastTransactionSent.get());
            player.latencyUtils.addRealTimeTask(proof, () -> {
                resetCursor();
                activeLayout = layout;
            });
        });
    }

    private void handleClickWindow(WrapperPlayClientClickWindow click) {
        if (player.gamemode == GameMode.CREATIVE) {
            return;
        }

        int containerId = click.getWindowId();
        int slot = click.getSlot();
        WindowClickType clickType = click.getWindowClickType();
        ItemType itemType = resolveItemType(click, clickType);

        boolean primaryQuickMove = clickType == WindowClickType.QUICK_MOVE && click.getButton() == 0 && slot >= 0;
        if (primaryQuickMove && quickMoveTick == clientTick && lastContainerId == containerId
                && (itemType == lastClickedItemType || itemType == ItemTypes.AIR || lastClickedItemType == ItemTypes.AIR)) {
            // Shift-double-click visits matching slots in a single client tick without moving the cursor.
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
        if (lastClickedTimestamp != 0L && elapsed >= 0L && elapsed <= MAX_CLICK_GAP_MS
                && containerId == lastContainerId
                && slot != lastSlot && slot != -999 && lastSlot != -999
                && itemType != ItemTypes.AIR
                && clickType != WindowClickType.SWAP && clickType != WindowClickType.QUICK_CRAFT
                && (itemType != lastClickedItemType
                || clickType == WindowClickType.THROW
                || clickType == WindowClickType.QUICK_MOVE)) {
            InventorySlotLayout layout = containerId == 0
                    ? InventorySlotLayout.player(player.getClientVersion())
                    : activeLayout;
            double distance = Math.min(layout.distance(lastSlot, slot), MAX_DISTANCE_SLOTS);
            ClickSample sample = new ClickSample(distance, elapsed / 1000.0);
            if (primaryQuickMove) {
                pendingQuickMove = sample;
            } else {
                samples.add(sample);
            }
        }

        lastContainerId = containerId;
        lastSlot = slot;
        lastClickedItemType = itemType;
        lastClickedTimestamp = now;
    }

    private void handleCloseWindow() {
        resetCursor();
        if (samples.size() <= MIN_EVALUATION_SAMPLES) {
            return;
        }

        decayInternalVl();
        evaluateSamples();

        int dropCount = (int) (samples.size() * (2.0 / 3.0));
        if (dropCount > 0) {
            samples.subList(0, dropCount).clear();
        }
    }

    private void evaluateSamples() {
        int n = samples.size();
        double firstDistance = samples.get(0).distance;
        boolean distanceVaries = false;
        double sumDistance = 0.0;
        double sumTime = 0.0;
        for (ClickSample sample : samples) {
            if (sample.distance != firstDistance) {
                distanceVaries = true;
            }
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
        double slope = (distanceVaries && varDistance > 0.0) ? (10.0 * covariance / varDistance) : Double.NaN;
        double pearson = (distanceVaries && varDistance > 0.0 && varTime > 0.0)
                ? (covariance / Math.sqrt(varDistance * varTime))
                : Double.NaN;
        double averageSpeed = meanDistance / (meanTime == 0.0 ? 0.01 : meanTime);

        if (meanTime > 2.0 && varTime < 0.01) {
            recordViolation(1.0, String.format(Locale.ROOT, "constant-speed mean=%.2fs var=%.4f", meanTime, varTime));
        }

        if (distanceVaries && Double.isFinite(slope) && slope > 0.3 && averageSpeed > 15.0 && varDistance > 0.1) {
            recordViolation(10.0, String.format(Locale.ROOT, "item-speed slope=%.2f speed=%.2f s/s", slope, averageSpeed));
        }

        if ((varDistance > 2.0 && varTime < 0.02) || (varDistance < 0.02 && varTime > 2.0)) {
            recordViolation(10.0, String.format(Locale.ROOT, "variance-mismatch varD=%.2f varT=%.4f", varDistance, varTime));
        }

        if (distanceVaries && Double.isFinite(slope) && (slope < 0.1 || pearson < 0.1) && meanDistance > 1.2) {
            recordViolation(10.0, String.format(Locale.ROOT,
                    "distance-indifferent slope=%.2f r=%.2f meanD=%.2f varD=%.2f",
                    slope, pearson, meanDistance, varDistance));
        }

        if (averageSpeed > 20.0) {
            double weight = GrimMath.clamp((averageSpeed / 2.0) - 15.0, 1.0, 50.0);
            recordViolation(weight, String.format(Locale.ROOT, "item-speed %.2f s/s", averageSpeed));
        }
    }

    private void recordViolation(double vlWeight, String details) {
        internalVl += vlWeight;
        if (flagAndAlert(details) && internalVl > INTERNAL_VL_MITIGATION_THRESHOLD && mitigateDamageMs > 0L) {
            player.mitigateDamage(mitigateDamageMs);
        }
    }

    private void decayInternalVl() {
        long now = System.currentTimeMillis();
        if (lastVlDecayMs != 0L && internalVl > 0.0) {
            double elapsedSeconds = Math.max(0.0, (now - lastVlDecayMs) / 1000.0);
            internalVl = Math.max(0.0, internalVl - elapsedSeconds);
        }
        lastVlDecayMs = now;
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
        activeLayout = InventorySlotLayout.GRID_FALLBACK;
    }

    private static ItemType resolveItemType(WrapperPlayClientClickWindow click, WindowClickType clickType) {
        ItemStack carried = click.getCarriedItemStack();
        if (carried != null && !carried.isEmpty() && carried.getType() != null) {
            return carried.getType();
        }
        Optional<HashedStack> hashedCarried = click.getCarriedHashedStack();
        if (hashedCarried != null && hashedCarried.isPresent() && hashedCarried.get().getItem() != null) {
            return hashedCarried.get().getItem();
        }
        // On 1.17+ clients, shift-clicking leaves the cursor empty and reports the moved stack in changed slots.
        if (clickType == WindowClickType.QUICK_MOVE) {
            Optional<Map<Integer, ItemStack>> slots = click.getSlots();
            if (slots != null && slots.isPresent()) {
                for (ItemStack changed : slots.get().values()) {
                    if (changed != null && !changed.isEmpty() && changed.getType() != null) {
                        return changed.getType();
                    }
                }
            }
            Map<Integer, Optional<HashedStack>> hashedSlots = click.getHashedSlots();
            if (hashedSlots != null) {
                for (Optional<HashedStack> changed : hashedSlots.values()) {
                    if (changed != null && changed.isPresent() && changed.get().getItem() != null) {
                        return changed.get().getItem();
                    }
                }
            }
        }
        return ItemTypes.AIR;
    }

    private record ClickSample(double distance, double seconds) {}
}
