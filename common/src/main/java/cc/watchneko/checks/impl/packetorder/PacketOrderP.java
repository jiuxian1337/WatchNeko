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
    private static final int NO_WINDOW = -1;
    private long lastTeleport;
    private boolean ready;
    private int closedWindow = NO_WINDOW;
    private boolean movementSeen;
    private boolean uncertain;
    private int pendingMitigations;
    private int invalidWindow = NO_WINDOW;

    public PacketOrderP(PlayerData player) {
        super(player);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!canObserve() || player.getClientVersion() != event.getServerVersion().toClientVersion()) {
            invalidate();
            return;
        }

        PacketTypeCommon type = event.getPacketType();
        if (event.isCancelled()) {
            if (type == PacketType.Play.Client.CLOSE_WINDOW || type == PacketType.Play.Client.CLICK_WINDOW
                    || type == PacketType.Play.Client.CLIENT_TICK_END
                    || WrapperPlayClientPlayerFlying.isFlying(type)) {
                invalidate();
            }
            return;
        }

        if (!ready || pendingMitigations != 0) return;

        if (WrapperPlayClientPlayerFlying.isFlying(type)) {
            if (!player.packetStateData.lastPacketWasOnePointSeventeenDuplicate) {
                if (movementSeen) uncertain = true;
                movementSeen = true;
            }
        } else if (type == PacketType.Play.Client.CLOSE_WINDOW) {
            int windowId = new WrapperPlayClientCloseWindow(event).getWindowId();
            // The client can reopen its own inventory without sending any packet.
            closedWindow = windowId > CompensatedOpenWindow.PLAYER_INVENTORY ? windowId : NO_WINDOW;
        } else if (type == PacketType.Play.Client.CLICK_WINDOW) {
            int windowId = new WrapperPlayClientClickWindow(event).getWindowId();
            if (player.openWindow.mustBeClosed() && closedWindow != NO_WINDOW
                    && windowId == closedWindow && invalidWindow == NO_WINDOW) {
                invalidWindow = windowId;
            }
        }
    }

    /** Called once a native or translated client tick-end packet has been processed. */
    public void onClientTickEnd() {
        if (!canObserve()) {
            invalidate();
            return;
        }

        int flagged = ready && !uncertain && pendingMitigations == 0 ? invalidWindow : NO_WINDOW;
        clearTick();
        ready = pendingMitigations == 0;
        if (flagged != NO_WINDOW) {
            flagAndAlert("clicked closed server container id=" + flagged);
        }
    }

    public void onUncertainTick() {
        invalidate();
    }

    public void beginInventoryMitigation() {
        pendingMitigations++;
        invalidate();
    }

    public void endInventoryMitigation() {
        if (pendingMitigations > 0) pendingMitigations--;
        invalidate();
    }

    private void invalidate() {
        clearTick();
        ready = false;
    }

    private void clearTick() {
        closedWindow = invalidWindow = NO_WINDOW;
        movementSeen = false;
        uncertain = false;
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
}
