/*
 * Based on TotemGuard's InventoryC and InventoryF checks.
 * Copyright (C) 2026 Bram and contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 * https://github.com/Bram1903/TotemGuard/tree/48655b552acd33db01b0f60056fa2e96abacc5a5
 */
package cc.watchneko.checks.impl.packetorder;

import cc.watchneko.checks.Check;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.type.PacketCheck;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.latency.CompensatedOpenWindow;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientCloseWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;

@CheckData(name = "PacketOrderP", description = "Clicked a server container that was closed in the same client tick", experimental = true, setback = -1)
public final class PacketOrderP extends Check implements PacketCheck {
    private final CloseTickState state = new CloseTickState();
    private long lastTeleport;

    public PacketOrderP(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!canObserve() || player.getClientVersion() != event.getServerVersion().toClientVersion()) {
            state.invalidate();
            return;
        }

        PacketTypeCommon type = event.getPacketType();
        if (event.isCancelled()) {
            state.onCancelled(type);
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(type)) {
            if (!player.packetStateData.lastPacketWasOnePointSeventeenDuplicate) {
                state.onMovement();
            }
        } else if (type == PacketType.Play.Client.CLOSE_WINDOW) {
            state.onClose(new WrapperPlayClientCloseWindow(event).getWindowId());
        } else if (type == PacketType.Play.Client.CLICK_WINDOW) {
            state.onClick(new WrapperPlayClientClickWindow(event).getWindowId(), player.openWindow.mustBeClosed());
        }
    }

    /** Called once a native or translated client tick-end packet has been processed. */
    public void onClientTickEnd() {
        if (!canObserve()) {
            state.invalidate();
            return;
        }

        String violation = state.onTickEnd();
        if (violation != null) {
            flagAndAlert(violation);
        }
    }

    public void onUncertainTick() {
        state.invalidate();
    }

    public void beginInventoryMitigation() {
        state.beginMitigation();
    }

    public void endInventoryMitigation() {
        state.endMitigation();
    }

    private boolean canObserve() {
        if (lastTeleport != player.lastServerTeleport) {
            lastTeleport = player.lastServerTeleport;
            return false;
        }
        return isEnabled() && player.isExperimentalChecks() && !player.disableGrim && !isExemptPermission()
                && player.supportsEndTick() && player.gamemode != GameMode.SPECTATOR && !player.inVehicle()
                && player.getSetbackTeleportUtil().hasAcceptedSpawnTeleport
                && !player.getSetbackTeleportUtil().blockOffsets
                && player.getSetbackTeleportUtil().pendingTeleports.isEmpty()
                && !player.packetStateData.lastPacketWasTeleport;
    }

    /** Packet-thread state; evidence is emitted only after a complete, observable client tick. */
    static final class CloseTickState {
        private static final int NO_WINDOW = -1;
        private boolean ready;
        private int closedWindow = NO_WINDOW;
        private boolean movementSeen;
        private boolean uncertain;
        private int pendingMitigations;
        private int invalidWindow = NO_WINDOW;

        void onClose(int windowId) {
            if (!ready || pendingMitigations != 0) return;
            // The client can reopen its own inventory without sending any packet.
            closedWindow = windowId > CompensatedOpenWindow.PLAYER_INVENTORY ? windowId : NO_WINDOW;
        }

        void onClick(int windowId, boolean certainlyClosed) {
            if (ready && pendingMitigations == 0 && certainlyClosed && closedWindow != NO_WINDOW
                    && windowId == closedWindow && invalidWindow == NO_WINDOW) {
                invalidWindow = windowId;
            }
        }

        void onMovement() {
            if (!ready || pendingMitigations != 0) return;
            if (movementSeen) uncertain = true;
            movementSeen = true;
        }

        void onCancelled(PacketTypeCommon type) {
            if (type == PacketType.Play.Client.CLOSE_WINDOW || type == PacketType.Play.Client.CLICK_WINDOW
                    || type == PacketType.Play.Client.CLIENT_TICK_END
                    || WrapperPlayClientPlayerFlying.isFlying(type)) {
                invalidate();
            }
        }

        String onTickEnd() {
            String result = ready && !uncertain && pendingMitigations == 0 && invalidWindow != NO_WINDOW
                    ? "clicked closed server container id=" + invalidWindow : null;
            clearTick();
            ready = pendingMitigations == 0;
            return result;
        }

        void invalidate() {
            clearTick();
            ready = false;
        }

        void beginMitigation() {
            pendingMitigations++;
            invalidate();
        }

        void endMitigation() {
            if (pendingMitigations > 0) pendingMitigations--;
            invalidate();
        }

        private void clearTick() {
            closedWindow = invalidWindow = NO_WINDOW;
            movementSeen = false;
            uncertain = false;
        }
    }
}
