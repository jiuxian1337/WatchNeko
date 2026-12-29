package cc.watchneko.utils.data.packetentity;

import cc.watchneko.player.PlayerData;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot;

import java.util.UUID;

public class PacketEntityNautilus extends PacketEntityTrackXRot {
    public PacketEntityNautilus(PlayerData player, UUID uuid, EntityType type, double x, double y, double z, float xRot) {
        super(player, uuid, type, x, y, z, xRot);
        this.trackEntityEquipment = true;
        setAttribute(Attributes.STEP_HEIGHT, 1.0f);
    }

    public boolean hasSaddle() {
        return hasItemInSlot(EquipmentSlot.SADDLE);
    }
}
