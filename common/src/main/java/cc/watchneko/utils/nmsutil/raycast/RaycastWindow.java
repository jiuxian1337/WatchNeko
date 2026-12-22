package cc.watchneko.utils.nmsutil.raycast;

import java.util.function.Consumer;

/** Only the first movement before the batch closes can supply a look. */
public final class RaycastWindow {
    private final Consumer<RaycastContext.Look> finish;
    private boolean pending;

    public RaycastWindow(Consumer<RaycastContext.Look> finish) {
        this.finish = finish;
    }

    public void open() {
        pending = true;
    }

    public void movement(boolean hasLook, float yaw, float pitch, float previousYaw, float previousPitch) {
        if (!pending) return;
        boolean turned = hasLook && (yaw != previousYaw || pitch != previousPitch);
        clear();
        finish.accept(turned ? new RaycastContext.Look(yaw, pitch) : null);
    }

    public void endTick() {
        if (!pending) return;
        clear();
        finish.accept(null);
    }

    public void clear() {
        pending = false;
    }
}
