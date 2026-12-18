package cc.watchneko.utils.data;

import cc.watchneko.predictionengine.MovementCollisionSolver.GroundContact;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;
import lombok.Getter;

// This is to keep all the packet data out of the main player class
// Helps clean up the player class and makes devs aware they are sync'd to the netty thread
public class PacketStateData {
    // True only while forwarding an inbound packet whose original movement input was already read.
    public boolean preViaMovementInput;
    // Position of the last non-instant START_DIGGING, mirroring the destroy position the server tracks.
    // Kept across cancelled digging because a 1.14.4+ client can resume the same block without another start.
    public Vector3i lastDiggingLoc = null;
    public boolean packetPlayerOnGround = false;
    public GroundContact groundContactBeforeTick;
    public boolean lastPacketWasTeleport = false;
    public boolean cancelDuplicatePacket, lastPacketWasOnePointSeventeenDuplicate = false;
    public boolean lastTransactionPacketWasValid = false;
    public int lastSlotSelected;
    public InteractionHand itemInUseHand = InteractionHand.MAIN_HAND;
    public long lastRiptide = 0;
    public boolean tryingToRiptide = false;
    public int slowedByUsingItemTransaction = Integer.MIN_VALUE;
    public boolean receivedSteerVehicle = false;
    // This works on 1.8 only
    public boolean didLastLastMovementIncludePosition = false;
    public boolean didLastMovementIncludePosition = false;
    // This works on 1.21.2+ only
    public boolean didSendMovementBeforeTickEnd = false;
    public KnownInput knownInput = KnownInput.DEFAULT;
    public Vector3d lastClaimedPosition = new Vector3d(0, 0, 0);
    public float lastHealth, lastSaturation;
    public int lastFood;
    public boolean lastServerTransWasValid = false;
    // If true, the player's rotation was forced to the horse's rotation only on 1.13-
    public boolean horseInteractCausedForcedRotation = false;
    // Whether the client is allowed to show the death screen; the client keeps that screen open
    // after respawning while it stays enabled.
    public boolean showsDeathScreen = true;
    @Getter
    private int slowedByUsingItemSlot = Integer.MIN_VALUE;
    @Getter
    private long itemUseRevision;

    public boolean isSlowedByUsingItem() {
        return slowedByUsingItemSlot != Integer.MIN_VALUE;
    }

    public void setSlowedByUsingItem(boolean slowedByUsingItem) {
        int slot = slowedByUsingItem ? lastSlotSelected : Integer.MIN_VALUE;
        if (slot != slowedByUsingItemSlot) {
            slowedByUsingItemSlot = slot;
            itemUseRevision++;
        }
    }

    public void setItemInUseHand(InteractionHand hand) {
        if (hand != itemInUseHand) {
            itemInUseHand = hand;
            itemUseRevision++;
        }
    }
}
