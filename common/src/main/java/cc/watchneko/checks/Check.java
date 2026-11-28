package cc.watchneko.checks;

import ac.grim.grimac.api.AbstractCheck;
import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.api.event.events.FlagEvent;
import cc.watchneko.WatchNekoAPI;
import cc.watchneko.player.PlayerData;
import cc.watchneko.utils.data.VectorData;
import cc.watchneko.utils.math.Vector3dm;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.jetbrains.annotations.NotNull;

import java.util.Locale;
import java.util.Objects;

import static com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying.isFlying;

// Class from https://github.com/Tecnio/AntiCheatBase/blob/master/src/main/java/me/tecnio/anticheat/check/Check.java
@Getter
public class Check extends GrimProcessor implements AbstractCheck {
    protected @NotNull
    final PlayerData player;
    public double violations;
    protected double buffer;
    private double decay;
    private double setbackVL;

    private String checkName;
    private String configName;
    private String alternativeName;
    private String displayName;
    private String description;

    private boolean experimental;
    @Getter(AccessLevel.NONE)
    private final boolean requiresExperimentalChecks;
    private @Setter boolean isEnabled;

    private volatile boolean exemptPermission;
    private boolean noSetbackPermission;
    private boolean noModifyPacketPermission;
    private long lastViolationTime;

    public Check(final @NotNull PlayerData player) {
        this.player = Objects.requireNonNull(player);

        final CheckData checkData = this.getClass().getAnnotation(CheckData.class);
        requiresExperimentalChecks = checkData != null && checkData.experimental() && checkData.requiresExperimentalChecks();
        if (checkData != null) {
            this.checkName = checkData.name();
            this.configName = checkData.configName();
            // Fall back to check name
            if (this.configName.equals("DEFAULT")) this.configName = this.checkName;
            this.decay = checkData.decay();
            this.setbackVL = checkData.setback();
            this.alternativeName = checkData.alternativeName();
            this.experimental = checkData.experimental();
            this.description = checkData.description();
            this.displayName = this.checkName;
        }

        reload();
    }

    public static boolean isTransaction(PacketTypeCommon packetType) {
        return packetType == PacketType.Play.Client.PONG ||
                packetType == PacketType.Play.Client.WINDOW_CONFIRMATION;
    }

    public static Vector3dm getInferredInput(PlayerData player) {
        VectorData data = player.predictedVelocity;
        if (data != null && data.preUncertainty != null) {
            data = data.preUncertainty;
        }
        while (data != null) {
            if (data.input != null) {
                return data.input;
            }
            data = data.lastVector;
        }
        return null;
    }

    public boolean isNoSetbackPermission() {
        return noSetbackPermission;
    }

    public boolean shouldModifyPackets() {
        return isDetectionEnabled() && !player.noModifyPacketPermission && !noModifyPacketPermission;
    }

    protected final boolean isDetectionEnabled() {
        return isEnabled && !player.disableGrim && !exemptPermission
                && (!requiresExperimentalChecks || player.isExperimentalChecks());
    }

    public final void updatePermissions() {
        if (configName == null || player.platformPlayer == null) return;
        final String id = configName.toLowerCase(Locale.ROOT);
        final String alias = alternativeName == null || alternativeName.equals("UNKNOWN") ? null : alternativeName.toLowerCase(Locale.ROOT);
        exemptPermission = hasCheckPermission("watchneko.exempt.", id, alias);
        noSetbackPermission = hasCheckPermission("watchneko.nosetback.", id, alias);
        noModifyPacketPermission = hasCheckPermission("watchneko.nomodifypacket.", id, alias);
    }

    private boolean hasCheckPermission(String prefix, String id, String alias) {
        return player.platformPlayer.hasPermission(prefix + id)
                || (alias != null && player.platformPlayer.hasPermission(prefix + alias));
    }

    public final boolean flagAndAlert(String verbose) {
        if (flag(verbose)) {
            alert(verbose);
            return true;
        }
        return false;
    }

    public final boolean flagAndAlert() {
        return flagAndAlert("");
    }

    public final boolean flag() {
        return flag("");
    }

    public final boolean flag(String verbose) {
        if (player.disableGrim || (requiresExperimentalChecks && !player.isExperimentalChecks()) || exemptPermission)
            return false; // Avoid calling event if disabled

        FlagEvent event = new FlagEvent(player, this, verbose);
        WatchNekoAPI.INSTANCE.getEventBus().post(event);
        if (event.isCancelled()) return false;

        boolean b = player.punishmentManager.handleViolation(this);
        if (!b) return false;
        lastViolationTime = System.currentTimeMillis();
        violations++;
        return true;
    }

    public final boolean canSetback() {

        if (player.disableGrim || (requiresExperimentalChecks && !player.isExperimentalChecks()) || exemptPermission)
            return false; // Avoid calling event if disabled

        return player.punishmentManager.handleViolation(this);
    }

    public final boolean flagWithSetback() {
        return flagWithSetback("");
    }

    public final boolean flagWithSetback(String verbose) {
        if (flag(verbose)) {
            setbackIfAboveSetbackVL();
            return true;
        }
        return false;
    }

    public final boolean flagAndAlertWithSetback() {
        return flagAndAlertWithSetback("");
    }

    public final boolean flagAndAlertWithSetback(String verbose) {
        if (flagAndAlert(verbose)) {
            setbackIfAboveSetbackVL();
            return true;
        }
        return false;
    }

    public final void reward() {
        violations = Math.max(0, violations - decay);
    }

    public final void rewardVL() {
        reward();
    }

    public void rewardBufferAndVL() {
        if (buffer == 0.0) {
            reward();
        } else {
            buffer = Math.max(0, buffer - decay);
        }
    }

    public final boolean isAboveSetbackVl() {
        return shouldSetback();
    }

    protected final long time() {
        return System.currentTimeMillis();
    }

    public final double getDecay() {
        return decay;
    }

    @Override
    public final void reload(ConfigManager configuration) {
        decay = configuration.getDoubleElse(configName + ".decay", decay);
        setbackVL = configuration.getDoubleElse(configName + ".setbackvl", setbackVL);
        displayName = configuration.getStringElse(configName + ".displayname", checkName);
        description = configuration.getStringElse(configName + ".description", description);

        if (setbackVL == -1) setbackVL = Double.MAX_VALUE;
        onReload(configuration);
    }

    @Override
    public void onReload(ConfigManager config) {

    }

    public boolean alert(String verbose) {
        return player.punishmentManager.handleAlert(player, verbose, this);
    }

    public boolean setbackIfAboveSetbackVL() {
        if (shouldSetback()) {
            return player.getSetbackTeleportUtil().executeViolationSetback();
        }
        return false;
    }

    public boolean shouldSetback() {
        return isDetectionEnabled() && !noSetbackPermission && violations > setbackVL;
    }

    public String formatOffset(double offset) {
        return offset > 0.001 ? String.format("%.5f", offset) : String.format("%.2E", offset);
    }

    public boolean isUpdate(PacketTypeCommon packetType) {
        return isFlying(packetType)
                || packetType == PacketType.Play.Client.CLIENT_TICK_END
                || isTransaction(packetType);
    }

    public boolean isTickPacket(PacketTypeCommon packetType) {
        if (isTickPacketIncludingNonMovement(packetType)) {
            if (isFlying(packetType)) {
                return !player.packetStateData.lastPacketWasTeleport && !player.packetStateData.lastPacketWasOnePointSeventeenDuplicate;
            }
            return true;
        }
        return false;
    }

    public boolean isTickPacketIncludingNonMovement(PacketTypeCommon packetType) {
        // On 1.21.2+ fall back to the TICK_END packet IF the player did not send a movement packet for their tick
        // TickTimer checks to see if player did not send a tick end packet before new flying packet is sent
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_2)
                && !player.packetStateData.didSendMovementBeforeTickEnd) {
            if (packetType == PacketType.Play.Client.CLIENT_TICK_END) {
                return true;
            }
        }

        return isFlying(packetType);
    }

}
